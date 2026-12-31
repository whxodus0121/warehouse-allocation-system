# 다중 물류센터 주문·재고 할당 시스템 — 모듈 및 클래스 설계

> **후속 결정** · 현재 만료 시간은 10분이다. 단일 센터안과 그리디안을 비교하고 묶음 후 예상 출고 건수로 평가한다. 이 문서의 초안과 충돌할 경우 [3-8~3-10 최신 기준](allocation-recovery-test-plan.md)을 적용한다.

> 상세 설계 3-1~3-3 · 현재 클래스와 초기 설계 대안(D-01~14)을 구분한다.

## 1. 범위와 설계 원칙

모듈별 표는 핵심 데이터와 책임을 요약한다. 필드 타입과 메서드 시그니처는 [실제 소스](../../src/main/java/com/warehouse)를 참조한다.

- 모듈러 모놀리식: 하나의 Spring Boot 애플리케이션과 PostgreSQL을 사용한다. 기능별 패키지로 책임을 나누되 초기부터 마이크로서비스나 메시지 브로커를 도입하지 않는다.
- 조율 계층에서 필요한 다른 패키지의 서비스와 저장소를 사용한다. 패키지 경계는 별도 빌드 모듈로 강제하지 않는다.
- 도메인 객체는 자신의 상태와 불변조건을 관리한다. 서비스는 여러 객체·모듈에 걸친 업무를 조율하고 Repository는 저장·조회 및 SQL 실행을 담당한다.
- JPA를 일반적인 객체 저장에 활용하되 실물·예정 재고의 원자적인 수량 변경은 Spring JDBC를 사용한다. 같은 재고 데이터의 조회도 JDBC로 통일한다. 두 기술을 사용하는 작업의 트랜잭션은 동일 DataSource 및 호환되는 트랜잭션 구성으로 묶는다.
- 할당 계획은 계산 결과이며 예약은 실제 확보된 업무 상태다. 계산의 최적성은 비용과 균형을 맞추되 정합성은 타협하지 않는다.

## 2. 패키지 구조와 호출 방향

`com.warehouse` 아래에서 `auth`는 세션과 권한, `common`은 오류·재시도·지표, `idempotency`는 요청 선점과 응답 재사용을 담당한다. `customer`와 `product`는 배송지와 상품을 조회한다. 나머지 패키지의 핵심 호출은 아래와 같다. 화살표는 실행 경로를 나타내며 공통 처리와 일부 저장소는 생략했다.

```mermaid
flowchart TD
    OrderController --> OrderService --> OrderCreationTransaction
    OrderCreationTransaction --> AllocationCandidateRepository
    OrderCreationTransaction --> AllocationService
    OrderCreationTransaction --> OrderRepository
    OrderCreationTransaction --> ReservationService --> InventoryService
    PaymentController --> PaymentService --> PaymentTransaction
    PaymentTransaction --> PaymentPlanner
    PaymentTransaction --> WarehouseCapacityRepository
    PaymentTransaction --> MockPaymentProcessor
    CancellationController --> CancellationService --> CancellationTransaction
    OrderExpirationScheduler --> OrderExpirationTransaction
    ReceiptController --> ReceiptService --> ReceiptTransaction
    ReceiptTransaction --> ReceiptRepository
    ReceiptTransaction --> ShortReceiptRepository
    ReallocationScheduler --> ReallocationTransaction
    ShipmentController --> ShipmentService --> ShipmentTransaction --> ShipmentOperations
```

`order`에서 생성·결제·취소·만료를 각각 다른 거래로 처리한다. `allocation`은 후보 조회와 계획 계산을 분리한다. `inventory`에서 입고와 복구를 처리하고 `reservation`은 확보 출처와 이력을, `warehouse`는 배송 권역과 날짜별 용량을, `shipment`는 실제 출고와 배송 완료를 다룬다.

## 3. Order 모듈

| 클래스 | 책임 및 주요 데이터 |
|---|---|
| `Order` | id, customerId, status, createdAt, expiresAt, deliveryDeadline, shippingAddress, items, totalAmount |
| `OrderItem` | id, productId, productName, unitPrice, quantity, cancelledQuantity |
| `ShippingAddress` | recipientName, phoneNumber, address, detailAddress, postalCode |
| `Order.Status` | [주문 상태와 전이](db-state-design.md) |
| `OrderService` | 주문 생성 입력 정규화, 후보 ID 수집과 쓰기 거래 재시도 |
| `OrderRepository` | Order와 OrderItem의 저장·조회 |

### D-01. 주문을 관리 단위로 묶기

OrderItem은 Order에 종속되므로 독립적인 쓰기 Repository를 만들지 않고 OrderRepository를 통해 관리한다. JPA 연관관계와 필요한 cascade를 사용한다. 주문 자체의 상태 변경은 `order.cancel()` 등 의미 있는 메서드로 제한한다. 하위 객체가 다른 서비스를 호출하지 않는다. `getItems()`가 변경 가능한 내부 List를 직접 반환하지 않도록 `List.copyOf(items)` 등을 사용한다. 얕은 복사이므로 OrderItem의 임의 변경도 별도 차단해야 한다. 주문 후 수정 가능 범위와 cascade 종류는 미정이다(주문 삭제를 자동 전파하는 정책까지 확정한 것은 아님).

- 대안: 각 OrderItem을 독립 저장하거나 외부에서 List/setter를 직접 조작.
- 선택 이유: 주문 단위의 불변조건과 금액의 변경 경로를 집중시킨다.
- 한계: 대량 개별 상품 조회가 필요한 경우 별도 읽기 쿼리가 필요할 수 있다.

### D-02. 상품과 배송지 스냅샷

상품명·단가를 OrderItem에, 실제 배송지 정보를 Order에 저장한다. 상품 가격이나 고객의 기본 배송지 변경이 기존 주문에 전파되지 않도록 한다. 배송지는 독립 ID를 갖지 않는 값 객체로 모델링하고 `@Embeddable` / `@Embedded`로 orders 테이블에 컬럼을 포함한다. 별도 배송지 스냅샷 테이블은 도입하지 않는다. 고객 주소 변경과 특정 주문 배송지 변경은 별도 업무로 취급한다.

- 대안: 상품·고객 주소 ID만 참조, 또는 독립 shipping_addresses 테이블.
- 비용: 중복 데이터 및 개인정보 보호 필요. 주문에 필요한 정보만 저장하고 배송지 변경 가능 시점·접근 제한·보존 정책은 후속 정의한다.

### D-03. 주문 금액과 상품 식별자

금액은 `BigDecimal`을 사용하고 전체 금액(`totalAmount`)을 주문에 저장한다. 반복 합산을 피하고 결제 기준 금액을 표현하는 목적이다. 외부 setter를 제공하지 않고 상품 변경이 허용되는 경우 Order에서 합계와 상품을 함께 갱신한다. 환불과 부분 취소 후의 원래 결제 금액·잔여 금액 의미는 미정이다. 성능 개선은 측정하지 않았다.

OrderItem에는 독립 ID를 사용하고 `UNIQUE(order_id, product_id)`로 동일 주문의 동일 상품 중복을 막는다. 여러 센터에 분산된 수량은 Reservation에 기록한다. 복합키 `(order_id, product_id)`도 가능하지만 예약 등 참조 테이블에서 하나의 FK를 사용하고 JPA 매핑을 단순화하기 위해 독립 ID를 선택했다. 동일 SKU를 별도의 가격 조건으로 여러 라인에 담는 기능은 현재 범위 밖이다.

## 4. Inventory 모듈

| 클래스 | 책임 및 주요 데이터 |
|---|---|
| `Inventory` | id, warehouseId, productId, physicalQuantity, reservedQuantity |
| `IncomingStock` | id, warehouseId, productId, expectedQuantity, reservedQuantity, expectedArrivalAt, status |
| `IncomingStock.Status` | 입고 건 상태 |
| `InventoryService` | 주문 시 후보 잠금 및 예약량 변경 |
| `InventoryRepository` | 실물 재고 조회 및 원자적 변경 SQL |
| `IncomingStockRepository` | 입고 건 조회 및 원자적 변경 SQL |

### D-04. 가용 재고는 계산값

`availableQuantity = physicalQuantity - reservedQuantity`. 예약량은 실물에 대한 유효한 임시 및 확정 예약을 포함한다. 가용 재고를 별도 저장하지 않아 세 수량의 동기화 부담을 피한다. 주문 금액과 달리 단순 뺄셈이며 재고 변경이 빈번하다. 실물 재고는 센터·상품 조합으로 유일하게 관리한다.

| 작업 | 실물 수량 | 예약 수량 |
|---|---:|---:|
| 실물 예약 | 유지 | +q |
| 예약 확정 | 유지 | 유지 |
| 예약 해제 | 유지 | -q |
| 예약 상품 출고 | -q | -q |
| 일반 입고 | +q | 유지 |

정상 실물 재고의 불변조건: `0 <= reservedQuantity <= physicalQuantity`. 예약 한 건의 수량은 양수이며 DB 제약을 적용한다. 출고·해제는 해당 예약의 상태 전이와 함께 처리하여 다른 고객의 예약을 차감하거나 중복 차감하지 않도록 한다.

### D-05. 재고 변경의 원자성 및 데이터 접근 방식

```sql
UPDATE inventory
SET reserved_quantity = reserved_quantity + :quantity
WHERE id = :inventoryId
  AND physical_quantity - reserved_quantity >= :quantity;
```

위 SQL은 양수 요청 검증을 전제로 한다. 영향을 받은 행이 1개이면 성공, 0개이면 부족 또는 대상 부재다. PostgreSQL Read Committed에서 동일 행을 갱신하는 경쟁 요청은 앞선 변경 결과에 대해 조건을 다시 평가한다. 자바 객체에서 검사 후 Dirty Checking만으로 저장하면 같은 값을 읽은 요청 간 경쟁을 방지하지 못한다. 비관적 락과 낙관적 락은 다른 유형의 경쟁에 필요할 때 사용할 수 있다.

InventoryService는 업무적 성공·실패를 판정하고 Repository는 SQL을 실행한다. 재고의 조회도 JDBC로 일관되게 처리한다. JPA로 조회한 관리 객체를 JDBC가 변경한 DB 값과 혼용하면 1차 캐시의 오래된 상태를 사용할 수 있고 후속 flush로 덮어쓸 위험도 있다. `refresh`/`clear`를 통한 관리도 가능하지만 이 모듈에서는 혼용을 피한다. JDBC로 조회한 객체의 변경은 명시적 SQL 없이 DB에 저장되지 않는다.

### D-06. 입고 예정 재고는 독립 모델

서로 다른 예정 도착 시각, 수량, 지연 및 취소를 갖는 입고 건을 합산 필드 하나로 저장하지 않는다. 현재 재고 우선 정책과 납기 충족 가능한 예정 재고 사용을 구현할 수 있도록 한다. 입고 전에 출고하는 것은 금지한다.

현재 구현에서 `StockSource`는 두 ID 중 하나만 가지며 같은 숫자의 실물 ID와 입고 ID를 구별한다. `AllocationService`와 `PaymentPlanner`는 이 키로 가용량을 관리한다. `InventoryService`는 출처별 조건부 확보·반환과 입고 예정분의 활성 예약 합계 검증을 담당한다. 정상 입고 시 양쪽 집계 검증과 출처 일괄 변경은 `ReceiptTransaction`과 `ReceiptRepository`가 맡는다. `ReceiptService`가 트랜잭션 밖에서 재시도를 제어하고 별도 빈 `ReceiptTransaction`이 업무와 멱등 응답 저장을 함께 처리한다. 주문·결제·입고의 해시와 제한된 재시도 정책은 `WriteSupport`에 있다.

정상 입고 예: 실물 100/예약 30, 입고 예정 50/예약 20이면 입고 후 실물 150/예약 50/가용 100이다. 실물 증가, 예약량 이전, 해당 Reservation의 재고 참조 변경, 입고 건의 종료를 원자적으로 처리한다. 입고 완료 건의 예약량을 다시 가용 재고로 집계하면 안 된다. 이 이전은 같은 예약 권한의 출처 변화이므로 예약 ID와 우선순위를 보존하는 방향이다.

부족 입고에서는 `ReceiptTransaction`이 추가 잠금과 배분 순서를 결정한다. `ShortReceiptRepository`는 잠금 SQL, 예약 분리, 배송·용량 조정, 작업 등록을 맡는다. 정상 입고의 일괄 이전은 유지한다.

`ReallocationScheduler`는 후보 조회와 각 작업의 실행, 롤백 후 실패 기록 호출을 분리한다. `ReallocationTransaction`은 한 작업의 잠금과 전량 재확보를 조율한다. `ReallocationRepository`는 부족 예약과 작업 상태를 DB에서 재검증한다. 과거 입고 건은 이미 RECEIVED여서 후보에 없다. 기존 PaymentPlanner의 부족 수량 대체 탐색을 재사용하고 이미 READY인 배송의 추가 거리 비용은 0으로 본다. 고객 선택이나 다른 고객의 예약 교환은 수행하지 않는다.

## 5. Reservation 모듈

| 클래스 | 책임 및 주요 데이터 |
|---|---|
| `Reservation` | id, orderItemId, inventoryId, incomingStockId, quantity, status, createdAt, priorityAt, shipmentId(선택적) |
| `Reservation.Status` | 임시·확정·부족·출고 및 이력 상태 |
| `ReservationService` | 주문 시 출처별 수량 확보 및 임시 예약 저장 |
| `ReservationRepository` | 예약 저장 및 조회 |

### D-07. 예약 모델 통합

실물/예정 재고 예약은 같은 구매 권한과 유사한 상태 전이를 가지므로 단일 Reservation으로 관리한다. `inventoryId`와 `incomingStockId` 중 정확히 하나가 존재하도록 객체 규칙과 DB CHECK를 적용한다. 각 ID는 대응하는 재고를 참조한다. 예약의 상품·센터는 재고 출처 및 주문 상품과 일치해야 한다. 두 예약 테이블로 분리하면 공통 만료·취소·입고 이전 처리가 중복될 수 있다. 통합의 비용은 재고 유형에 따른 분기와 참조 제약 관리다.

### D-08. 만료는 주문 단위, 우선순위는 예약 단위

- `Order.expiresAt`: 주문서 진입 시 결정하며 추가 확보·재할당 시 갱신하지 않는다. 확정된 기간은 최초 생성 시각부터 정확히 10분(600초)이다. 유효한 임시 주문이 만료되면 임시 예약 전체를 해제한다. 결제 확정 주문은 임시 만료 대상에서 제외한다.
- `Reservation.createdAt`: 현재 예약 레코드 생성 시점.
- `Reservation.priorityAt`: 최초 재고 확보 성공 시각을 나타내며 재할당 후에도 보존한다. 부족 입고는 결제 완료 우선이며 같은 상태·시각은 예약 ID 오름차순이다. 일반 주문의 전역 FIFO는 보장하지 않는다.

개별 예약 만료는 추가 확보 시점마다 마감이 달라지고 부분 만료가 발생할 수 있어 선택하지 않았다. 주문 만료와 결제 경쟁은 하나의 상태 전이 승자만 허용하는 조건부 변경 또는 락으로 해결한다. 만료 스케줄러 지연과 무관하게 결제 시 만료 시각을 검사한다.

### D-09. 재할당 이력 보존

센터·재고를 대체할 때 기존 Reservation을 `REALLOCATED` 등 종료 상태로 보존하고 신규 Reservation을 생성한다. 신규 레코드는 원래의 priorityAt과 주문 상품 참조를 유지한다. 기존 예약 종료 및 새로운 예약 확보는 원자적으로 처리한다. 실패 시 기존 권한을 보존한다. 단, 입고된 동일 재고의 출처 이전(D-06)은 대체 재고 재할당과 구분한다.

`previousReservationId`는 현재 요구사항에 필요하지 않아 제외했다. orderItemId로 과거 예약 기록을 조회하되 복수 분기에서 정확한 대체 계보까지 복원하지는 못한다. 일부 수량만 이전하거나 교환하는 경우의 레코드 분리 및 이력 보존 규칙은 미정이다. 활성 예약만 합산하고 종료 이력을 수량 집계에 넣지 않는다.

## 6. Allocation 모듈

| 클래스 | 책임 |
|---|---|
| `AllocationService` | 후보 필터링, 단일 센터 탐색, 부분 할당 계획 |
| `AllocationCandidateRepository` | 재고 후보와 배송 조건 조회 |
| `AllocationService.Demand`, `Candidate` | 상품별 수요와 후보 입력 |
| `AllocationService.Plan`, `Allocation` | 전체 계획 및 출처별 배정 |
| `PaymentPlanner` | 결제 시 유효한 확보분을 유지하며 부족분과 용량 재검토 |

### D-10. 계산과 실제 확보를 분리

AllocationService는 전달받은 입력으로 계산하고 저장소나 다른 업무 서비스에 직접 접근하지 않는다. 수요와 후보 목록을 전달하며, allocation 모듈이 order 내부 엔티티에 의존하지 않는 계약을 사용한다. 계획은 메모리에만 존재하고 예약에 성공한 결과만 DB에 남긴다. 다른 요청으로 재고가 변할 수 있으므로 실제 확보 시 조건을 재검증한다.

대안은 allocations 테이블에 계산 계획을 저장하는 것이다. 장애 후 계획을 재사용할 수 있지만 오래된 계획을 복원할 위험과 관리 비용이 있다. 이미 커밋된 예약은 복구해야 할 권한이므로 영속화하고, 확보하지 못한 계획은 최신 데이터로 재계산한다. Outbox는 커밋된 업무의 후속 이벤트 누락을 방지할 필요가 있을 때 사용하는 별개 패턴이다. 현재 외부 브로커 또는 Outbox 도입을 확정하지 않았다.

### D-11. 필수 제약과 점수, 탐색 알고리즘

권역, 납기, 보호량을 반영한 가용량과 출고 용량을 확인한다. 단일 센터안과 여러 센터를 조합한 안을 비교한다. 확보 수량과 완전 확보 상품 수를 먼저 보고 거리 합에 추가 출고당 20km를 더한 비용을 비교한다. 수요 예측과 안전재고 감점은 [확장 아이디어](allocation-recovery-test-plan.md)다.

- 대안: 거리/점수만으로 순차 선택, 또는 복수 센터 조합 전수·최적화 탐색.
- 선택 이유: 일반적인 단일 센터 충족 경로를 단순하게 유지하고 복잡한 경우에도 정상 대응한다.
- 한계: 다중 센터 조합의 최적해를 놓칠 수 있다. 재고 부족이 드물다는 가정은 실제 기업 통계로 검증되지 않았으므로 정확성의 전제조건으로 두지 않는다. 합성 환경에서 단일 센터 충족 가능 비율 95/70/30% 등을 비교할 수 있다(실험 설계 예시).

## 7. Warehouse 모듈

| 클래스 | 책임 및 주요 데이터 |
|---|---|
| `Warehouse` | id, name, region, dailyCapacity(기본 설정값 후보) |
| `WarehouseCapacity` | warehouseId, capacityDate, capacity, allocatedCapacity |
| `WarehouseRepository` | 센터 정보 저장·조회 |
| `WarehouseCapacityRepository` | 날짜별 용량 조회 및 조건부 UPDATE |

### D-12. 날짜별 용량 및 확보 시점

센터·출고일별 용량 레코드를 관리하고 `UNIQUE(warehouse_id, capacity_date)`를 적용한다. 현재 사용량을 자정 초기화하는 대안은 미래 출고 일정과 과거 기록을 표현하기 어렵다. 임시 예약에서는 출고 가능 여부만 조회하고 결제 확정에서 실제 용량을 원자적으로 확보한다. 조회만으로 용량을 보장할 수는 없다.

결제 시 기존 배정을 우선하고 부족 수량만 적격 센터 여러 곳에 나눌 수 있다. 후보 순위는 확정 권한이 아니며 최신 정보 재검증이 필요하다. 전량을 확보할 수 없으면 원래 예약과 만료 시각을 유지하고 재확인을 안내한다. 고객의 동의 없이 배송 조건을 변경하거나 결제를 확정하지 않는다. 대체 예약과 용량의 확보 전에 기존 재고 권한을 해제하지 않는다(원자적 교체). 외부 결제는 초기 모의 처리 범위이며 실제 PG의 승인·취소·보상 흐름은 별도 문제다.

이 방식은 임시 주문의 용량 선점을 줄이지만 결제 시 용량 경쟁이 발생하고 탐색 제한으로 더 좋은 대체 센터를 놓칠 수 있다. `PaymentPlanner`는 잠금 후 기존 배송 기한까지의 후보를 다시 평가하고, 예약별로 출고일과 용량 ID를 보존한다. `PaymentTransaction`은 센터·출고일별 상품 수량을 합산하고 `WarehouseCapacityRepository`로 조건부 확보한다. 실제 출고 후 소비량 관리 방식은 후속 설계다. 출고 완료에 따른 사용량을 무조건 해제해 같은 날짜 용량을 재사용하지 않도록 후속 모델에서 정의한다.

## 8. Shipment 모듈

| 클래스 | 책임 및 주요 데이터 |
|---|---|
| `Shipment` | id, orderId, warehouseId, 출고 일정, status, 출고·도착 시각 |
| `Shipment.Status` | 준비·출고·배송 완료·취소 등 |
| `ShipmentService` | 출고·배송 완료 요청 조율 |
| `ShipmentRepository` | 배송 정보 저장 및 조회 |

### D-13. 배송 단위와 예약 연결

하나의 주문이 여러 센터를 사용하면 센터별 출고 단위로 Shipment를 생성한다. 동일 센터에서도 배송 기한에 따라 출고 단위가 복수일 수 있다. 가능한 한 묶음 출고한다(BD-10). Shipment에는 여러 Reservation이 연결될 수 있고, Reservation에는 최대 하나의 shipmentId가 있다. 별도 ShipmentItem은 만들지 않는다. 예약에 이미 상품·수량·재고 출처가 있으므로 중복 모델을 줄일 수 있다.

하나의 Reservation을 여러 배송에 걸쳐 부분 출고하는 기능은 기본 모델에서 지원하지 않는다. 현재의 분할 배송은 서로 다른 Reservation을 묶거나 나누는 범위다. 입고 부족이나 부분 취소로 수량을 분리하면 기존 예약을 SUPERSEDED로 종료하고 분리한 행에 기존 우선 시각을 유지한다. 출고된 예약의 수량을 임의 변경하지 않는다. 하나의 Shipment에 연결되는 예약의 주문과 센터가 일치해야 한다.

`CancellationTransaction`과 `ShipmentTransaction`은 READ COMMITTED에서 멱등 키 확보 후 주문을 먼저 잠근다. 같은 주문의 분할 배송은 서로 기다리지만 취소와 동시 완료가 서로의 결과를 놓치지 않는다. 상품 → 예정 재고 → 실물 → 용량 → 예약 → 배송 → 복구 작업 순으로 필요한 행만 ID순으로 잠근다. 정상 입고가 출처를 바꿀 수 있어 예정 재고 잠금 뒤 실물 ID를 다시 읽고 대상 불일치 시 거래를 재시도한다.

`OrderProgress.refresh`는 호출자의 트랜잭션에서 변경 후 상품별 수량을 다시 집계한다. 배송만 세는 방식보다 조회 범위가 넓지만 배송이 없는 부족분도 판정할 수 있다. 예약·배송·수량·주문 상태와 멱등 응답을 함께 커밋한다.

`ShipmentTransaction`은 배송 잠금과 예약 검증을 마친 뒤 `ShipmentOperations.databaseTime()`으로 출고 시각을 얻는다. 거래 시작 시각을 쓰면 잠금 대기 중 자정을 넘긴 경우 전날 용량을 사용할 수 있다. DB 조회 한 번을 추가해 날짜 검사와 출고 기록에 동일한 시각을 사용한다.

## 9. Customer / Product 모듈

| 클래스 | 책임 |
|---|---|
| `Customer`, `CustomerAddress` | 고객 및 등록 배송지 정보 |
| `CustomerService`, `CustomerRepository` | 고객 및 배송지 조회·관리 |
| `Product`, `Product.Status` | 상품 ID, 이름, 가격, 판매 상태 |
| `ProductService`, `ProductRepository` | 상품 조회 및 판매 상태 관리 |

### D-14. 판매 중단과 삭제의 구분

상품 판매 중단은 `ACTIVE` → `INACTIVE` 상태 변경으로 처리한다. 기존 주문·재고의 참조를 유지하고 판매 재개 시 동일 상품 식별자를 활용한다. 신규 주문은 비활성 상품을 제외하고 이미 생성된 주문의 이행·취소는 허용한다. 판매 중단은 물리적 삭제와 다르며 개인정보 삭제 등 다른 종류의 삭제 정책을 일괄 정의하지 않는다.

## 10. 정합성 검증 계획

아래는 설계 당시의 인수 조건이다. [검증 기록](allocation-recovery-test-plan.md)과 [실제 장애 복구 결과](fault-recovery.md)에서 실행 범위를 구분한다.

| 시나리오 | 기대 결과 |
|---|---|
| 재고 30개에 1개씩 100개 동시 예약 | 성공 30, 부족 70, 예상 외 오류 0, 최종 예약량 30(별도 자원 제한 없는 조건) |
| JDBC 변경 후 기존 객체와 재조회 객체 | 기존 값 유지, 새 조회는 자신의 트랜잭션 변경 결과 반영 |
| 예약 기록 저장 실패 | 관련 재고 증가 롤백, 고립된 예약량 없음 |
| 일부 예약 성공 후 다른 품목 실패 | 성공한 권한 보존, 미충족량 정확히 표현, 만료 시 모두 해제 |
| 추가 확보 후 만료 | 최초 주문 마감 유지, 중복 만료·결제 경쟁에서 이중 해제 없음 |
| 예정 50/예약 20 정상 입고 | 실물 및 예약량 이전, 이중 가용량 집계 없음 |
| 예정 예약 20/실제 17 입고 | 우선순위에 따른 17개 이내 확보, 부족 3개 대체 탐색, 초과 예약 없음 |
| 재할당 도중 실패 | 기존 권한 보존, 신규 권한의 중복 생성 없음 |
| 계획 계산 후 재고 선점 또는 프로세스 종료 | 최신 상태로 재계산, 커밋된 예약 보존, 재시도 중복 방지 |
| 출고 용량 결제 경쟁 | 한도 초과 없음, 복수 센터의 합산 용량 검증, 실패 시 기존 유효 예약 유지 |
| 출고/취소 또는 배송 완료 동시 요청 | 상태 전이 승자 일관성, 이중 차감/복구 없음, 전체 배송 완료 상태 정확 |
| 상품명·가격·기본 주소 변경/판매 중단 | 기존 주문 스냅샷 불변, 신규 판매만 제한 |
| 단일 센터 충족 비율별 합성 주문 | 주문 성공률, 평균 센터 수, 거리, P95/P99, 탐색 제한 실패율 비교 |

## 11. 확장 범위

입고 지연에 대한 고객 선택, 운송 중단과 검수 후 반품은 후속 설계다. 현재 [업무 API와 거래 경계](api-transaction-design.md)는 생성부터 배송 완료까지의 내부 처리와 모의 결제를 대상으로 한다.
