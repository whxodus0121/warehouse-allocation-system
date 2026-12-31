# 다중 물류센터 주문·재고 할당 시스템 — DB 및 상태 전이 설계

> **후속 결정** · 11개는 최초 논리 모델이다. 멱등 키와 배송 권역을 포함한 핵심 13개에 V2 복구 작업 1개를 추가해 현재 업무 테이블은 14개다. 부분 반품은 심화 설계에서 다룬다. 이 문서의 초안과 충돌할 경우 [3-8~3-10 최신 기준](allocation-recovery-test-plan.md)을 적용한다.

> 상세 설계 3-4, 3-5 · Flyway V1~V4 기준

## 1. 범위 및 변경 이력

기존 비즈니스 정책(BD-01~12)과 12월 14일 모듈·클래스 설계(D-01~14)를 이어서 구체화한다. DB의 참조·수량 제약과 상태 전이, 수량 집계 규칙을 정한다. 12월 15일 논의에서 합의한 내용과 남은 상태 설계를 위한 추가 결정(아래 명시)을 포함한다. 초안 이후 수행한 SQL 마이그레이션과 동시성 테스트는 [검증 결과](../../README.md), 보호량 측정은 [V4 실험](../benchmarks/database-optimization/protection-v4/README.md)에 정리했다.

- 신규 상태 결정: 부분 확보/부분 출고는 기존 주문 상태와 수량으로 표현한다. 부족 예약 `SHORTFALL`, 분리 종료 `SUPERSEDED`, 회수 `RECOVERED`를 도입한다.
- 이전 제안 `inventory_history`는 보류한다. 기존 주문·예약·입고·배송 기록을 재사용한다. 모든 재고 변경을 재현할 수 있다고 가정하지 않는다. 초기 재고·수동 조정·파손 및 회수 검수 기록이 필요해지면 별도 기록을 검토한다.
- `reserved_capacity`는 이미 출고한 양도 포함하는 의미로 `allocated_capacity`로 정한다. 날짜별 용량 단위는 초기 기준 상품 개수로 선정한다(추가 결정).
- 기존 `OrderItem`에 `cancelled_quantity`를 추가한다. 최초 주문 수량/가격 및 전체 주문 금액은 유지하고 유효 주문량을 계산한다. 실제 PG 및 정산 원장, 배송비·세금·할인·환불 상세는 범위 밖 또는 후속 설계다.

## 2. 공통 DB 설계 원칙

| 항목 | 결정 및 이유 | 대안/한계 |
|---|---|---|
| PK | BIGINT GENERATED ALWAYS AS IDENTITY, 단일 DB가 ID 발급 | UUID는 독립 ID 생성에 유리; IDENTITY는 순번 무결/커밋순 보장 아님 |
| FK | DB에서 참조 무결성 보장, ON DELETE RESTRICT 기본 | 애플리케이션 검증만으로는 경쟁·직접 SQL 오류에 취약 |
| UNIQUE | 업무상 자연키 중복 금지 | 독립 PK만으로 업무 중복 방지 불가 |
| CHECK | 한 행의 수량 범위 및 참조 형태 검증 | 여러 행의 합계, 동시성, 상태 전이 전체는 보장하지 않음 |
| 시간 | TIMESTAMPTZ / Java Instant, 업무 날짜 DATE / LocalDate | 한국 시간 기준 업무일, DB 타임존 원문 보존 아님 |
| 금액 | NUMERIC(19,2) / BigDecimal | 부동소수점 오차 회피, 허용 단위·반올림 정책 별도 |
| 상태 | VARCHAR(30) + CHECK, JPA EnumType.STRING | 문자열 공간 및 이름 변경 마이그레이션 비용 |
| 인덱스 | 조회 패턴 중심, 중복 인덱스 제거 | 쓰기/공간 비용, 실제 효과는 EXPLAIN ANALYZE로 검증 |

실물 재고 조회와 변경은 JDBC를 기본으로 사용한다. JPA의 관리 엔티티와 JDBC 변경을 같은 데이터에 무분별하게 혼용하지 않는다.

## 3. 업무 테이블과 외래 키

[V1~V4 원본](../../src/main/resources/db/migration)에서 외래 키 17개를 추적했다. V1은 핵심 13개 테이블을 만들고 V2는 부족 예약당 최대 한 건의 복구 작업을 추가한다. V3·V4는 보호량 함수를 교체한다. Flyway 이력 테이블은 제외한다.

```mermaid
erDiagram
    customers ||--o{ customer_addresses : registers
    customers ||--o{ orders : places
    warehouses ||--o{ warehouse_delivery_regions : serves
    warehouses ||--o{ warehouse_capacities : schedules
    warehouses ||--o{ inventory : holds
    warehouses ||--o{ incoming_stocks : receives
    warehouses ||--o{ shipments : dispatches
    products ||--o{ inventory : stocked
    products ||--o{ incoming_stocks : expected
    products ||--o{ order_items : ordered
    orders ||--o{ order_items : contains
    orders ||--o{ shipments : splits
    order_items ||--o{ reservations : reserves
    inventory |o--o{ reservations : physical
    incoming_stocks |o--o{ reservations : incoming
    shipments |o--o{ reservations : groups
    reservations ||--o| reallocation_jobs : triggers
    idempotency_keys {
        bigint id PK
        varchar requester_id
        varchar operation
        varchar request_key
    }
```

예약은 두 재고 출처 중 정확히 하나를 참조한다. 배송지는 주문에 복사하며 배송 권역은 코드로 조회한다. 멱등 기록은 요청자·작업·키 조합으로 식별하고 주문 FK를 두지 않는다.

## 4. 컬럼과 제약조건

모든 테이블은 `id BIGINT ... IDENTITY PRIMARY KEY`를 기본으로 한다. 아래 `*_id` 참조는 BIGINT, 수량은 INTEGER, 시각은 TIMESTAMPTZ, 금액은 NUMERIC(19,2), 상태는 VARCHAR(30), 복구 작업 상태는 VARCHAR(16)이다. `?`는 nullable, 나머지는 NOT NULL을 기본으로 한다. 요청자를 나타내는 requester_id는 외래 키가 아닌 문자열이다.

| 테이블 | 핵심 컬럼 | 주요 제약 |
|---|---|---|
| customers | name, phone_number | PK |
| customer_addresses | customer_id, recipient_name, phone_number, address, detail_address?, postal_code, region_code | FK customer |
| products | name, unit_price, status | 가격 >= 0, ACTIVE/INACTIVE |
| warehouses | name, region, daily_capacity | daily_capacity >= 0; 날짜별 행 생성 시 기본값 |
| warehouse_capacities | warehouse_id, capacity_date (DATE), capacity, allocated_capacity | UNIQUE(warehouse_id, capacity_date), 0 <= allocated_capacity <= capacity |
| inventory | warehouse_id, product_id, physical_quantity, reserved_quantity | UNIQUE(product_id, warehouse_id), 0 <= reserved_quantity <= physical_quantity |
| incoming_stocks | warehouse_id, product_id, expected_quantity, reserved_quantity, received_quantity?, expected_arrival_at, received_at?, status | expected_quantity > 0, 0 <= reserved_quantity <= expected_quantity, received_quantity >= 0; 종료 시 reserved_quantity=0 |
| orders | customer_id, status, created_at, expires_at, delivery_deadline, total_amount, recipient_name, phone_number, address, detail_address?, postal_code, region_code | 금액 >= 0, expires_at > created_at; 배송지 스냅샷 |
| order_items | order_id, product_id, product_name, unit_price, quantity, cancelled_quantity | UNIQUE(order_id, product_id), quantity > 0, 0 <= cancelled_quantity <= quantity, unit_price >= 0 |
| reservations | order_item_id, inventory_id?, incoming_stock_id?, shipment_id?, quantity, status, created_at, priority_at | quantity > 0, 정확히 하나의 재고 FK, 상태별 참조 검증 |
| shipments | order_id, warehouse_id, scheduled_shipping_date (DATE), shipped_at?, delivered_at?, recovered_at?, status | 상태별 시각 조건, 주문/센터 일치 검증 |
| warehouse_delivery_regions | warehouse_id, region_code, distance_km, estimated_minutes, region_type | UNIQUE(warehouse_id, region_code), PRIMARY/ALTERNATIVE |
| idempotency_keys | requester_id, operation, request_key, request_hash, response_status?, response_body?, response_location?, created_at, expires_at | UNIQUE(requester_id, operation, request_key) |
| reallocation_jobs | reservation_id, status, retry_count, next_retry_at, last_error?, created_at, completed_at? | UNIQUE(reservation_id), PENDING/COMPLETED/FAILED/CANCELLED |

배송지 스냅샷은 orders에만 보관한다. 고객의 등록 주소 수정은 기존 주문에 영향을 주지 않는다. 상품 판매 중단은 INACTIVE로 처리한다. 기존 주문의 배송·취소는 계속 가능하다. 모의 결제는 저장한 상품별 단가와 유효 수량의 곱을 합산한다. 실제 정산은 지원하지 않는다.

### 4.1 핵심 SQL 제약 예시 (전체 마이그레이션 아님)

```sql
-- inventory
UNIQUE (product_id, warehouse_id),
CHECK (physical_quantity >= 0),
CHECK (reserved_quantity >= 0 AND reserved_quantity <= physical_quantity)
-- reservations: 정확히 하나의 출처
CHECK ((inventory_id IS NOT NULL) <> (incoming_stock_id IS NOT NULL))
-- order_items
CHECK (quantity > 0 AND cancelled_quantity BETWEEN 0 AND quantity)
-- warehouse_capacities
CHECK (allocated_capacity BETWEEN 0 AND capacity)
```

상품 ID 일치, Shipment의 주문/센터 일치, 여러 예약 합계와 주문량 일치는 Service에서 검증한다. 복합 FK용 중복 product_id 및 추가 UNIQUE를 피한다. 이 선택은 직접 SQL로 업무 규칙을 위반할 수 있다는 한계가 있다. 예약/주문 상품의 상품 ID, 센터 및 출처 식별 정보는 허용된 전이 외에 임의 변경하지 않는다.

### 4.2 보조 인덱스

- V1은 PENDING 주문의 만료 시각·ID, 예약의 상품 행·입고 우선순위·배송 참조, 배송의 주문 참조, 입고의 상품·예정 시각, 멱등 기록의 만료 시각을 인덱싱한다.
- V2는 복구 큐의 `idx_reallocation_due`, 부족 출처의 `idx_shortfall_source`, 원센터 입고 이력의 `idx_incoming_origin`을 추가한다. 우선순위 시각 동률은 예약 ID로 해소하며 커밋 순서를 보장하지 않는다.
- [인덱스 실험](../benchmarks/database-optimization/README.md)과 [V4 함수 검증](../benchmarks/database-optimization/protection-v4/README.md)을 구분한다. V4는 인덱스를 바꾸지 않는다.

## 5. 상태 전이

### 5.1 Order

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> CONFIRMED : 유효시간 내 전체 유효 수량 확보 및 용량 확보
    PENDING --> EXPIRED : 마감 도달
    PENDING --> CANCELLED : 전체 취소
    CONFIRMED --> SHIPPING : 첫 출고
    CONFIRMED --> CANCELLED : 전체 취소
    SHIPPING --> DELIVERED : 유효 주문량 전부 배송 완료
```

- PENDING: 부분 확보와 전체 확보를 같은 상태로 관리한다. 유효 주문량 전부가 확보되고 만료되지 않았을 때만 결제 확정이 가능하다. 부족량이 남으면 결제 차단 또는 고객이 부족분 부분 취소 후 명시적으로 확정한다. 동의 없이 수량·기한 변경 금지.
- CONFIRMED: 모의 결제 및 출고 용량 확보 완료, 아직 미출고. 입고 부족이 발생해도 결제 상태는 유지하고 부족량을 노출한다. SHIPPING: 일부라도 반출된 주문. 부족량이 남아도 상태를 되돌리지 않는다.

[V3](../../src/main/resources/db/migration/V3__protect_shipping_shortfalls.sql)는 protected_quantity에서 SHIPPING도 결제된 주문으로 취급한다. 재할당과 부족 입고도 같은 기준을 쓴다. 이미 출고한 수량은 용량 사용분으로 남겨 다른 예약을 취소하거나 부족 처리할 때 반환하지 않는다.

[V4](../../src/main/resources/db/migration/V4__avoid_repeated_shortfall_scans.sql)는 같은 함수의 본문만 교체한다. 기존 LEFT JOIN은 일반 계획에서 유효한 부족 예약마다 자기 예약을 다시 찾을 수 있었다. 자기 ID는 외부 행에 의존하지 않고 예약 PK로 유일하다. 따라서 대상 존재 여부와 비교할 정렬 키를 각각 비상관 서브쿼리로 구한다. 신규 주문과 현재 센터·상품의 유효 집합에 없는 복구 ID는 전량 보호한다. 그 외에는 (미결제 여부, 우선 시각, 예약 ID) 순으로 자기보다 앞선 수량만 합산한다.

권리의 기준 시각은 SQL 문장의 시작 시각이다. 원센터 잠금 이후 별도 문장으로 다시 읽고 조건부 UPDATE에서도 재검증한다. V4는 잠금 순서·트랜잭션·인덱스를 변경하지 않는다. 유효한 복구 요청이면 자기 조회가 두 번 발생할 수 있으며, 권리 집합 자체를 만드는 비용은 남는다. [업무 함수 측정과 실행 계획](../benchmarks/database-optimization/protection-v4/README.md)을 참조한다.

취소는 미확보분, SHORTFALL, 미출고 확보분 순으로 처리한다. 부족분에는 반환할 재고가 없다. 부분 취소 시 원예약을 SUPERSEDED로 남기고 취소분과 잔량을 분리한다. 부족분의 기존 작업은 취소하고 잔량에는 priority_at과 작업 재시도 정보를 이월한다. 행 수가 늘지만 중복 반환 없이 이력을 보존한다.

출고 용량은 센터·날짜별로 확보한다. `shipped_at`에 저장하는 시각의 서울 날짜와 `scheduled_shipping_date`가 같아야 한다. 이 조건은 출고 거래에서 검사하며 배송 완료일에는 적용하지 않는다.

출고 시 실물과 예약을 함께 차감해 가용량을 유지한다. 배송 완료 시 예약은 SHIPPED로 두고 배송만 DELIVERED로 바꾼다. 전량 취소를 먼저 판정하고 각 상품의 최초 수량에서 취소량을 뺀 값이 완료 배송의 출고 수량 합과 모두 일치해야 주문을 DELIVERED로 바꾼다. 10개 중 6개 완료 후 4개 부족이면 SHIPPING이고 그 4개를 취소하면 DELIVERED다.
- DELIVERED: 모든 비취소 주문 수량이 실제 배송 완료(해당 예약의 Shipment=DELIVERED)이고 유효 수량 > 0. 단순히 생성된 Shipment가 전부 완료되었다는 조건만 사용하지 않는다. 동일 주문의 동시 배송 완료와 취소는 주문 잠금 규칙으로 직렬화한다.
- CANCELLED: 전량 취소가 실제 확정되었고 진행 중 회수가 없다. 일부 취소는 상태를 추가하지 않고 수량으로 표현한다. EXPIRED: 미결제 임시 주문에만 적용한다. 결제된 주문은 만료되지 않는다.
- 실물 및 예정 재고의 임시 예약 만료는 PENDING 주문 잠금 후 별도 DB 시각을 판정하고 HELD → EXPIRED 조건부 전이의 실제 수량만 reserved_quantity에서 차감한다. 확정·취소·종료 주문과 미도래 주문은 변경하지 않는다. 잘못된 상품·출처 또는 수량 불일치는 해당 주문 전체를 롤백한다. 실물 수량, 출고 용량, 멱등 응답과 과거 예약 기록은 보존한다.
- 종료 주문을 재개하지 않는다. 결제/만료/취소 경쟁에서는 주문 행 잠금 또는 조건부 전이로 단일 승자를 보장한다. 스케줄러가 늦어도 `now >= expires_at`이면 결제 거절한다.

### 5.2 Reservation

| 상태 | 의미 / 재고 반영 |
|---|---|
| HELD | 임시 확보, 실물 또는 예정 재고 reserved_quantity 포함 |
| CONFIRMED | 결제 확정 확보, HELD에서 전환 시 예약량 중복 증가 금지 |
| SHORTFALL | 기존 확보가 무효화된 미충족 권한, 과거 출처와 priority_at 보존; 현재 재고·출고 확보량에는 포함하지 않음 |
| SHIPPED | 실물 재고에서 반출 완료, 활성 예약량 제외 |
| CANCELLED / EXPIRED | 고객 취소 / 임시 만료에 따른 종료 |
| REALLOCATED | 대체 출처 확보로 기존 예약 종료 |
| SUPERSEDED | 일부 수량을 분리할 때 원래 행 종료, 자식 수량과 원래 양 일치 |
| RECOVERED | 후속 설계 · 반출된 상품의 취소 회수 완료(검수 후), 기존 반출 기록 보존 |

```mermaid
stateDiagram-v2
    [*] --> HELD
    HELD --> CONFIRMED : 결제
    HELD --> EXPIRED
    HELD --> CANCELLED
    HELD --> REALLOCATED
    HELD --> SUPERSEDED
    HELD --> SHORTFALL
    CONFIRMED --> SHIPPED
    CONFIRMED --> CANCELLED
    CONFIRMED --> SUPERSEDED
    CONFIRMED --> SHORTFALL
    SHORTFALL --> REALLOCATED
    SHORTFALL --> SUPERSEDED
    SHORTFALL --> CANCELLED
    SHORTFALL --> EXPIRED
```

행 단위 전이다. 재할당·분리로 생긴 새 행은 이전 행의 우선권을 이어받는다. 배송 완료는 배송과 주문에 기록하고 SHIPPED 예약은 그대로 둔다.

부분 수량 예: 기존 5개 예약 중 3개 확보 가능, 2개 부족이면 기존 5개를 SUPERSEDED로 종료하고 3개 HELD/CONFIRMED 및 2개 SHORTFALL 생성. 확보량과 우선순위는 보존하고 원래 행과 새 행을 동시에 집계하지 않는다. 한 예약의 부분 취소도 같은 방식(잔여 활성 + 취소 수량 행)으로 처리한다. 취소량 증가는 OrderItem과 함께 원자적으로 처리한다. 실제 출고된 예약은 분리하지 않는다. 별도 계보 FK는 추가하지 않으므로 정확한 재할당 그래프는 복원되지 않는다.

### 5.3 IncomingStock

입고 API는 실제 도착 수량을 처리한다. 아래 지연·취소 이벤트 처리와 배송의 INTERCEPT_REQUESTED 이후 전이는 후속 설계다.

| 전이 | 조건 및 처리 |
|---|---|
| SCHEDULED → DELAYED | 도착 예정 변경, 납기 재평가 및 대체 탐색; 유효한 기존 권한은 대체 확보 전 해제하지 않음 |
| DELAYED → DELAYED | 추가 일정 변경, 같은 입고 건 유지 |
| SCHEDULED/DELAYED → RECEIVED | 실제 입고 처리(예정과 실제 수량 별도 보존), 한 번만 실행 |
| SCHEDULED/DELAYED → CANCELLED | 입고 불가, 해당 예약의 대체 탐색/부족 권한 처리 |

실물과 입고 예정 수량을 한 필드로 합치면 아직 도착하지 않은 물량을 출고하거나 입고 시 두 번 셀 수 있다. 정상 입고 전후의 변화는 다음과 같다. 검수 수량을 q, 해당 입고의 활성 예약 합계를 h로 둔다.

| 대상 | 변경 | 보존 |
| --- | --- | --- |
| inventory | physical_quantity + q, reserved_quantity + h | 기존 다른 주문의 예약량 |
| incoming_stocks | reserved_quantity = 0, received_quantity = q, 받은 시각과 RECEIVED 기록 | expected_quantity, 예정 시각 |
| HELD·CONFIRMED | incoming_stock_id를 비우고 inventory_id 지정 | ID, 상태, 수량, created_at, priority_at, 배송 연결 |
| 종료 예약 및 주문·배송·용량 | 변경 없음 | 과거 출처, 주문 상태와 기한, 계획한 출고량 |

RECEIVED/CANCELLED는 종료 상태다. 검수량 q가 활성 예약량 h보다 작을 때도 입고를 완료한다. 실물과 실물 예약량은 각각 q만큼 증가하고 예정 예약량은 0이 된다. CONFIRMED부터, 이후 HELD 순으로 각 상태 안에서 priority_at과 예약 ID 오름차순으로 배분한다. 실제 배정이 0이면 기존 예약을 SHORTFALL로 바꾸고 배송 연결을 제거한다. 일부 배정이면 원본을 SUPERSEDED 이력으로 보존하고 확보분과 부족분을 분리한다. 부족분의 incoming_stock_id는 원센터·상품을 찾는 과거 출처다. 부족한 확정 수량만큼 용량을 돌려주고 CONFIRMED가 하나도 남지 않은 READY만 CANCELLED로 전환한다.

#### V2 재할당 작업

[마이그레이션](../../src/main/resources/db/migration/V2__reallocation_jobs.sql)은 기존 테이블과 시드를 재생성하지 않는다. reallocation_jobs.reservation_id는 FK이자 UNIQUE다. 부족 수량은 예약에서 읽는다. PENDING만 (next_retry_at, id) 부분 인덱스로 탐색한다. RECEIVED 원센터·상품과 SHORTFALL 출처별 부분 인덱스는 보호량 조회를 지원한다.

| 상태 | 의미 |
| --- | --- |
| PENDING | 최초 실행, 자원 대기 또는 일시 오류 후 재시도. completed_at은 NULL |
| COMPLETED | 부족분 전량 대체, 기존 부족 행은 REALLOCATED 또는 분리 시 SUPERSEDED |
| FAILED | 정합성 오류, 시도 소진 또는 배송 기한 경과. 부족 권리는 남겨 담당자 검토 |
| CANCELLED | 주문 취소·만료 또는 대상 예약 종료 |

종료 시 completed_at을 기록한다. retry_count는 오류 횟수이며 자원 대기와 구별한다. last_error에는 고정 코드만 넣는다. 만료 거래는 SHORTFALL도 EXPIRED로 전환하고 남은 작업을 종료하되 실제 재고 반환량에는 HELD만 포함한다.

### 5.4 Shipment

| 전이 | 조건 및 처리 |
|---|---|
| READY → SHIPPED | 연결된 유효 확정 예약 전체가 실물 재고, 출고일 용량 확보, 원자적 차감 |
| READY → CANCELLED | 출고 전 취소 또는 대체, 미사용 용량 반환 |
| SHIPPED → DELIVERED | 배송 완료 확인 |
| SHIPPED → INTERCEPT_REQUESTED | 후속 설계 · 운송 중단 요청(재고 증가 금지) |
| INTERCEPT_REQUESTED → SHIPPED | 중단 실패, 배송 계속 |
| INTERCEPT_REQUESTED → DELIVERED | 중단 중 배송 완료가 확인됨 |
| INTERCEPT_REQUESTED → RECOVERED | 실제 회수·검수 완료, 판매 가능 수량만 실물 증가, 취소량 확정 |

모의 승인 후 같은 거래에서 READY 배송을 생성한다. 기존 센터·날짜의 단일 예약은 HELD에서 CONFIRMED로 변경하며 배송을 연결한다. 다른 센터로 전량 이동하면 원본은 REALLOCATED, 날짜나 센터가 나뉘면 SUPERSEDED로 종료한다. 자식 행은 원래 priority_at을 이어받고 배송별 수량 합이 원본과 같아야 한다.

Shipment는 센터별/출고일별 묶음 단위를 표현한다. 미출고 예약에만 재할당 및 배송 연결 변경을 허용한다. 기존 Shipment의 예약이 모두 제거되면 CANCELLED, 일부만 제거되면 READY 유지 및 해당 수량만 용량 반환. 부족 예약은 READY에 그대로 연결하지 않고 계획을 재조정한다. 출고 이후 용량은 회수 여부와 무관하게 소비된 것으로 유지한다. 동일 예약은 한 Shipment에서만 전량 출고한다. 초기 회수는 Shipment 단위 전량 회수를 기준으로 한다(추가 범위 결정). 회수 실패 이후 반품·부분 회수·검수 불합격의 상세 기록 및 실제 환불은 3-9 후속 설계이며 기존 회수 가능 시 취소 정책을 제거하는 결정은 아니다.

## 6. 수량 및 용량 불변식

- 실물 재고: `available = physical_quantity - reserved_quantity`. reserved_quantity는 해당 출처 HELD/CONFIRMED 합계와 일치한다. 예정 재고도 종료 전 같은 원칙 적용. 출고 시 physical/reserved 동시 차감. 실제 회수 검수 전 재고 증가 없음.
- 주문 상품: `effective = quantity - cancelled_quantity`. 활성 확보 + SHIPPED 수량 <= effective. SHIPPED는 배송 완료된 수량도 포함하며 회수 확정된 RECOVERED는 제외한다. 미충족량 = effective - 활성 확보 - SHIPPED. SHORTFALL은 미충족량 중 기존 우선권 보존분이며 중복 집계하지 않는다. 취소량과 RECOVERED/취소 이력은 같은 트랜잭션에서 일치시킨다.
- 용량: `allocated_capacity`는 해당 센터·일자의 미출고 확보량 + 이미 출고하여 소비한 양. 임시 단계는 조회만, 결제에서 조건부 UPDATE로 확보. 출고 시 감소시키지 않는다. 출고 전 취소/부족/이전 시 미사용 양만 반환. 출고일 변경은 기존 날짜 용량 반환 및 새 날짜 확보를 원자적으로 처리하며 실제 출고 날짜와 확보 날짜가 맞아야 한다. 과거 용량으로 다른 날짜 출고 금지.
- 과거 D-12의 대체 한 곳 제한은 해제했다. 원본이 단일 행으로 전량 이동하면 REALLOCATED, 여러 센터나 날짜에 나뉘면 원센터 잔량과 관계없이 SUPERSEDED다. 분할한 각 행은 원본 priority_at을 유지하며 확정 수량 합계는 원본 수량과 같다.
- 주문 관련 동시 전이는 동일 주문 행을 먼저 잠그는 방향으로 통일하고 필요 시 order_items 행을 잠근다. 주문 상품만 변경하는 경로도 공통 잠금 규칙을 우회하지 않는다. 여러 주문/재고/용량 행을 다루는 전체 잠금 순서와 교착 재시도는 [거래 설계](api-transaction-design.md)에 정리했다. CHECK는 갱신 손실과 여러 행 합계를 방지하지 못한다.

## 7. 검증 기준과 사례

| 시나리오 | 기대 결과 |
|---|---|
| 동일 센터·상품 중복 INSERT | UNIQUE 위반 |
| 예약 출처 둘 다 NULL / 둘 다 존재 | CHECK 위반 |
| 잘못된 상품/배송 주문 연결 | Service에서 거절 |
| 서로 다른 센터에서 같은 주문 상품 6+5 예약 경쟁 (요구 10) | 10 초과 확보 없음 |
| 결제와 만료 동시 요청 | 하나의 상태 전이 승리, 중복 해제 없음 |
| 예정 50/예약 20, 실제 17 | 확보 17, 부족 권한 3, 재고 음수 없음 |
| 부분 취소/분리/재할당 실패 | 원래 권한과 수량 일치, 종료 기록 중복 집계 없음 |
| 출고량 300/확보 800/한도 1000 | 출고 후 allocated=800, 신규 최대 200 |
| 부족 예약이 남은 채 생성 배송 전부 완료 | 주문 DELIVERED 금지 |
| 운송 중단 요청/실패/회수 재전송 | 검수 완료 전 복구 없음, 중복 회수 없음 |
| 상품 역탐색/만료/입고 우선순위 조회 | EXPLAIN ANALYZE로 인덱스 사용·정렬·비용 확인 |

## 8. 후속 단계 및 한계

[회귀 검증 기록](allocation-recovery-test-plan.md)에는 실제 PostgreSQL에서 확인한 제약과 경쟁 조건이 정리돼 있다. 운송 중단·회수·반품은 상태 후보와 업무 흐름만 기술했다.
