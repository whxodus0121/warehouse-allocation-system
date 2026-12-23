# 다중 물류센터 주문·재고 할당 시스템 — API 및 트랜잭션 설계

> **후속 결정** · 임시 예약은 최초 주문 생성부터 10분이다. 결제 시 기존 배정 중 출고 가능한 수량을 유지하고 부족분은 여러 적격 센터로 분할할 수 있다. 이 문서의 초안과 충돌할 경우 [3-8~3-10 최신 기준](allocation-recovery-test-plan.md)을 적용한다.

> 2026-12-16 | 상세 설계 3-6, 3-7 | 구현 전 설계 기준안

## 1. 범위와 이전 설계와의 관계

12월 14일 클래스 설계(D-01~14), 12월 15일 DB·상태 설계 및 기존 비즈니스 정책(BD-01~12)을 이어서 API 계약과 트랜잭션·동시성 제어 기준을 정한다. 외부 PG/TMS는 모의 처리 범위다. 초안 작성 이후 주문 생성과 만료 처리를 구현했다. 현재 검증 범위는 [README](../../README.md)에 정리했다.

- 주문 생성과 임시 예약은 단일 API·단일 쓰기 트랜잭션으로 처리한다. 재고 부족은 정상적인 부분 성공으로 기록하고 시스템 오류는 전체 롤백한다.
- 주문 단위 만료(개별 예약 타이머 없음), 기존 예약 우선권, 결제 시 출고 용량 실제 확보, 재할당 시 원자적 교체를 유지한다.
- 멱등성 기록용 `idempotency_keys`를 추가한다. 기존 11개 논리 테이블에 더해 총 12개로 변경한다. 별도 할당 계획·재고 이력·ShipmentItem 테이블은 추가하지 않는다.
- 이 문서의 보존 기간 7일, 만료 조회 100건, 재시도 2회 추가는 초기 설계 설정값이며 성능 또는 운영 통계로 검증된 수치가 아니다. 임시 예약 유효시간은 최초 주문 생성부터 10분(600초)으로 확정했다.

## 2. API 계약

기본 경로 `/api/v1`, JSON 요청/응답. 인증된 요청자 정보와 리소스 소유권을 서버에서 확인한다. Controller는 DTO·입력 검증·응답 변환, Service는 업무 검증·상태 변경·트랜잭션, Repository는 데이터 접근을 담당한다. Entity를 그대로 노출하지 않는다. 결제·취소·입고·출고는 업무 요청이지 임의의 상태 PATCH가 아니다.

| Method / 경로 (기본 경로 생략) | 역할 | 성공 응답 | 멱등성 Key |
|---|---|---|---|
| POST /orders | 주문서 진입 및 임시 확보 | 201 + 주문 및 부족량 | 필수 |
| GET /orders/{orderId} | 현재 상태·수량·배송 현황 | 200 | 없음 |
| GET /orders | 본인 주문 목록, 페이지네이션 | 200 | 없음 |
| POST /orders/{orderId}/payments | 모의 결제, 용량 확보, 주문 확정 | 200 + 확정 결과 | 필수 |
| POST /orders/{orderId}/cancellations | 전량/부분 취소 요청 | 200 또는 운송 중단 접수 202 | 필수 |
| POST /incoming-stocks/{id}/receive | 실제 입고, 예약 이전 및 부족 처리 | 200 | 필수 |
| POST /incoming-stocks/{id}/delay | 일정 변경·납기 재평가 | 200 | 필수 |
| POST /shipments/{id}/dispatch | 실물 반출 및 재고 차감 | 200 | 필수 |
| POST /shipments/{id}/deliver | 배송 완료 및 주문 상태 갱신 | 200 | 필수 |

조회 API·응답 코드의 세부 형식은 설계 보완안이다. 입고·출고 요청은 물류 운영자만 허용한다. 로컬 프로필의 Spring Security HTTP Basic으로 CUSTOMER·OPERATOR 역할과 인증 주체의 고객 ID를 제공하며, 변경 요청의 CSRF 보호를 유지한다. 주문 생성 시 배송지, 결제 시 주문의 소유권을 검증한다. 나머지 업무 API의 소유권 검증은 구현 단계에서 추가한다. [로컬 기반 구현](allocation-recovery-test-plan.md#현재-로컬-기반-구현)을 참조한다. 초기 마스터 데이터 등록 API, 재탐색 및 고객의 납기 변경 동의, 운송 중단 결과·회수 API는 3-8/3-9에서 확정한다. 202는 회수 완료나 환불 확정을 의미하지 않는다. 결제·취소는 별도 영속 리소스를 생성한다고 가정하지 않는다. 결제 원장 및 실제 PG 승인 ID는 후속 범위다.

### 2.1 주문 생성 예시

```http
POST /api/v1/orders
Idempotency-Key: checkout-abc-123
Content-Type: application/json
```

```json
{
  "addressId": 11,
  "items": [{"productId": 20, "quantity": 10}]
}
```

고객 ID, 상품 단가, 주문 합계, 배송 가능 여부는 서버에서 확인·계산한다. 주소는 소유권 검증 후 스냅샷으로 저장한다. 고객이 선택할 배송 옵션의 표현은 할당 설계에서 결정한다.

```json
{
  "orderId": 1001,
  "status": "PENDING",
  "expiresAt": "2026-12-16T06:15:00Z",
  "paymentAvailable": false,
  "items": [
    {"orderItemId": 501, "productId": 20, "requestedQuantity": 10,
     "cancelledQuantity": 0, "reservedQuantity": 7, "shortageQuantity": 3}
  ]
}
```

응답은 예시 시각이며 실제 예약 유효기간은 최초 생성 시각부터 10분이다. 201 Created, `Location: /api/v1/orders/1001`. 주문을 생성했으므로 부분 확보 또는 전량 미확보도 정상 결과로 반환한다. 기존 확보분의 권리를 유지하고 고객 동의 없이 수량/납기를 변경하지 않는다. `paymentAvailable`은 응답 시점의 참고값이지 결제 성공 보장이 아니다. 결제에서 현재 확보량과 용량을 다시 확인한다.

#### 현재 주문 생성 계약

- 요청 DTO는 `addressId`, `items[].productId`, `items[].quantity` 및 선택적인 `deliveryDeadline`으로 구성한다. 중복 상품·비양수 수량·소수 수량·누락 필드는 400, 판매 중단/미등록 상품은 400, 소유하지 않은 배송지 또는 없는 배송지는 404다. 인증 주체에서 고객 ID를 가져온다.
- 명시 기한은 현재 시각 이후의 한국 시간 당일·익일 20시만 받는다. 기한 생략 시 아직 지나지 않은 당일·익일 20시를 모두 평가한다. 총 확보 수량 내림차순, 완전 확보 품목 수 내림차순, 비용 점수 오름차순, 예상 출고 건수 오름차순, 거리 합 오름차순, 빠른 기한 순으로 선택한다. 지정 기한과 커밋된 기한은 유지한다. 미지정 기한만 잠금 후 최신 후보를 기준으로 선택하며 롤백 후 새 시도에서 다시 결정할 수 있다. 현재 달력 날짜 기준이며 휴일 및 사용자 배송 옵션 조회는 후속 범위다.
- 최초 주문은 PENDING, 만료는 생성 시각 +10분, 실제 확보 수량만 HELD로 기록한다. 최초 확보 성공 직후 시각을 `created_at`과 `priority_at`에 사용한다. 금액은 요청 수량 전체와 가격 스냅샷을 기준으로 서버에서 산정한다. 응답에 `deliveryDeadline`, `totalAmount`도 포함한다. `paymentAvailable`은 전량 확보 및 아직 만료되지 않았음을 나타내는 참고값이다.
- Location은 주문 식별 경로다. POST 생성 및 내부 만료·실물 예약 해제를 구현했다. GET 조회 및 납기 변경은 후속 범위다.

### 2.2 결제·취소·입고 예시

```http
POST /api/v1/orders/1001/payments
Idempotency-Key: pay-123
```

결제 본문은 비워 둔다. 주문 ID를 정규화한 POST 경로를 해시하고 고객과 `PAY_ORDER` 작업으로 키를 구분한다. 최초 성공 시 HTTP 200과 아래 구조의 JSON을 저장한다. Location은 주문 생성(201)에만 필수다. 금액은 주문 상품의 단가 스냅샷과 취소분을 제외한 수량으로 계산한다.

```json
{"orderId":1001,"status":"CONFIRMED","amount":25000.00,"shipmentIds":[701,702]}
```

```http
POST /api/v1/orders/1001/cancellations
Idempotency-Key: cancel-123
```

```json
{"items": [{"orderItemId": 501, "quantity": 3}]}
```

부분 취소 수량은 양수이고 잔여 취소 가능량 이내여야 한다. 전량 취소는 모든 유효 수량을 명시한다. 출고 이후 취소는 기존 BD-09를 유지하며 운송 중단 가능 시 접수만 하고 실제 회수·검수 전에는 재고 증가 및 취소 확정을 하지 않는다. 부분 회수·환불 상세는 3-9에서 정의한다.

```http
POST /api/v1/incoming-stocks/201/receive
Idempotency-Key: receive-201-001
```

```json
{"receivedQuantity": 70}
```

`receivedQuantity`는 검수된 실제 입고 수량(0 이상)이며 하나의 입고 건은 한 번만 완료된다. 예정 수량과 실제 수량을 따로 보존한다. `delay` 요청의 새 예정 시각, `dispatch`/`deliver`의 완료 시각 및 요청자 검증은 업무 상태에 맞춰 적용한다. 시각은 ISO 8601 offset 포함 값으로 교환하고 업무 날짜는 Asia/Seoul 기준 DATE를 사용한다.

### 2.3 오류 및 입력 검증

Bean Validation으로 필수 값·범위·형식 및 중복 상품 입력을 검증하고, Service에서 소유권·유효 상품·상태 전이·수량·만료를 검증한다. 중복 상품 행은 초기 계약에서 거절한다. `@RestControllerAdvice`가 업무 예외를 공통 응답으로 매핑한다.

| HTTP | 예시 업무 코드 |
|---|---|
| 400 | INVALID_REQUEST (형식/수량 오류) |
| 401/403 | UNAUTHENTICATED / FORBIDDEN |
| 404 | ORDER_NOT_FOUND / RESOURCE_NOT_FOUND |
| 409 | ORDER_EXPIRED, INSUFFICIENT_RESERVATION, CAPACITY_UNAVAILABLE, INVALID_STATE, IDEMPOTENCY_KEY_CONFLICT, PAYMENT_FAILED(모의 결제) |
| 503 | TEMPORARY_CONFLICT (재시도 소진 등 일시적 DB 경쟁) |
| 500 | INTERNAL_ERROR (예상하지 못한 장애) |

```json
{"code":"CAPACITY_UNAVAILABLE","message":"기존 배송 기한에 출고할 용량이 부족합니다.","requestId":"trace-123"}
```

오류 코드는 초기 계약 제안이다. 409는 업무 상태와의 충돌을 표현한다. 일반 조회 GET에는 페이지네이션을 적용한다(초기 정렬은 created_at, id 내림차순). 내부 SQL 오류·개인정보는 응답 및 로그에 노출하지 않는다.

## 3. 멱등성 설계 (T-01)

### 선택 근거

클라이언트 재전송 금지나 프로세스 메모리만으로는 응답 유실·서버 재시작·다중 인스턴스 경쟁을 막을 수 없다. DB UNIQUE를 이용해 업무 처리권을 먼저 확보하고, 업무 결과 및 재전송 응답을 동일 트랜잭션에 기록한다. 조회 API에는 적용하지 않는다.

```sql
CREATE TABLE idempotency_keys (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    requester_id VARCHAR(128) NOT NULL,
    operation VARCHAR(80) NOT NULL,
    request_key VARCHAR(100) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_status INTEGER,
    response_body TEXT,
    response_location TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    UNIQUE (requester_id, operation, request_key),
    CHECK (expires_at > created_at)
);
CREATE INDEX idx_idempotency_expiry ON idempotency_keys(expires_at);
```

DDL은 후보이며 실행 전 검토가 필요하다. `requester_id`는 인증된 고객/운영자 등 유형까지 포함한 안정적 식별자, `operation`은 정규화한 업무 이름이다. `request_hash`는 메서드·대상 리소스 ID·의미상 동일하게 정규화한 요청 DTO의 SHA-256 등으로 생성한다. 같은 업무의 다른 주문/입고 건에 동일 Key를 재사용하면 hash 불일치로 거절한다. 요청 내용 정규화 규칙 및 응답 보안/크기는 구현에서 검증한다.

```sql
INSERT INTO idempotency_keys
(requester_id, operation, request_key, request_hash, created_at, expires_at)
VALUES (:actor, :operation, :key, :hash, :createdAt, :expiresAt)
ON CONFLICT (requester_id, operation, request_key) DO NOTHING;
```

1. 인증·형식 검증 후 할당 후보 inventory ID를 조회할 수 있다. 주문 할당과 자동 기한의 결정은 재고 잠금 뒤에 수행한다. 기존 Key 조회는 빠른 경로일 뿐, 경쟁 방지는 INSERT가 담당한다.
2. 쓰기 트랜잭션 시작 후 Key INSERT. 1행이면 업무 실행 권한 확보. 0행이면 Read Committed의 다음 별도 SELECT에서 기존 커밋 결과 확인(선행 경쟁 트랜잭션의 종료까지 대기 가능).
3. 동일 hash면 원래 HTTP 상태·본문·필요한 Location을 재전송한다. 다르면 409. 현재 주문 상태는 GET에서 별도 조회한다. Key가 정리 작업으로 사라졌다면 거래를 다시 시작하여 INSERT부터 수행한다.
4. 권한 획득자는 업무 변경 및 응답 저장 후 COMMIT. 업무 성공 응답은 커밋 뒤 전송한다. 예상된 부분 확보는 정상 결과로 저장한다.
5. 시스템 장애·결제 실패 등 롤백되는 업무는 Key도 롤백한다. 이 경우 동일 Key로 재시도할 수 있으며 과거 실패 응답을 영구 고정하지 않는다. 검증 오류는 초기 설계에서 저장하지 않는다.

보존 7일은 초기 설정값. 만료 후 정리된 Key의 주문 생성은 신규 주문으로 취급한다(오래된 재전송과 재주문을 구분할 수 없음). 결제·입고·출고 등 단회 업무는 상태 검증으로도 중복 실행을 막는다. 부분 취소는 Key 보존 기간 이후 동일 요청임을 구분할 수 없으므로 잔여 취소량을 검증하되 별개의 취소로 처리될 수 있음을 계약에 명시한다. 만료 Key 삭제는 짧은 독립 트랜잭션에서 제한된 배치로 수행한다. 미완료 Key만 별도 커밋하는 방식은 사용하지 않는다.

**현재 구현** — 고객 유형과 ID(`CUSTOMER:<id>`), 업무명 `CREATE_ORDER`, 키로 요청 처리권을 구분한다. SHA-256 입력은 메서드·경로·주소 ID·정규화된 기한(생략 표식 포함)·상품 ID 순으로 정렬한 상품/수량이다. 순서가 다른 동일 품목은 같은 요청으로 처리한다. 응답 DTO를 동일 쓰기 거래에서 JSON으로 직렬화해 HTTP 상태·본문·Location을 보관한다. 7일 만료 필드를 저장하며 정리 스케줄러는 아직 없다. 유효한 재전송은 기존 응답을 재사용한다.

## 4. 트랜잭션 경계 (T-02~T-06)

기본 PostgreSQL Read Committed, Spring의 단일 DataSource와 호환되는 트랜잭션 매니저를 사용한다. 진입점의 공개 서비스 메서드에 트랜잭션을 설정하고 하위 서비스는 같은 트랜잭션에 참여한다(REQUIRED). 계산·원격 I/O·재시도 대기는 가능한 한 밖으로 옮긴다. 예상하지 못한 오류는 전체 롤백(checked 예외의 롤백 조건도 명시). 같은 객체 내부 호출로 `@Transactional` 프록시를 우회하지 않도록 트랜잭션 진입과 호출을 분리한다.

| 업무 | 하나의 커밋 단위 | 업무 실패 처리 |
|---|---|---|
| 주문 생성 | Key + Order/OrderItem 생성 + 임시 예약 및 재고 갱신 + 응답 | 재고 부족은 부분 성공 커밋; DB 오류는 전체 롤백 |
| 결제 | Key + Order 검증 + 용량 확보 + 필요시 재할당 + 모의 결제 + 예약/배송/주문 확정 + 응답 | 실패 시 기존 임시 예약 및 만료 시각 유지 |
| 취소 | Key + 주문/예약 상태 및 취소량 + 미출고 재고/용량 반환 + 모의 환불 | 이미 출고된 물품은 회수 전 반환 금지 |
| 예약 만료 | 주문 1건 + 모든 미결제 예약 해제 + EXPIRED | 한 주문의 실패는 다른 주문에 전파하지 않음 |
| 정상 입고 | Key + 입고 건 종료 + 실물 수량 반영 + 예약 출처 이전 | 오류 시 전체 롤백 |
| 부족 입고 | Key + 우선순위 배분 + 실물 반영 + 부족 예약/용량/배송 조정 + 입고 종료 | 기존 권한 보존; 후속 대체 탐색 실패 시 SHORTFALL 유지 |
| 재할당 | 주문/관련 예약 검증 + 신규 출처 및 필요한 용량 확보 + 기존 출처 및 미사용 용량 해제 + 배송 계획 수정 | 실패 시 기존 유효 권한 보존 |
| 출고 | Key + 유효 확정 예약/용량 확인 + physical/reserved 차감 + SHIPPED 전이 + Order 갱신 | 중간 실패 전체 롤백 |
| 배송 완료 | Key + Shipment 완료 + 모든 유효 주문량 배송 확인 및 Order 갱신 | 일부 배송 완료만으로 주문 DELIVERED 금지 |

### 4.1 주문 생성과 경쟁 시 대체 후보 (T-02)

상품별 독립 커밋은 락 유지 시간을 줄일 수 있지만 장애 후 미시도/실패/완료를 구분하는 재개 모델이 필요하다. 주문 단위 커밋을 유지한다. 현재 OrderService는 쓰기 거래 밖에서 정규화·해시와 권역·상품별 inventory ID 수집만 수행한다. 재고량 및 날짜 용량이 0이라는 이유로 후보를 미리 제외하지 않는다. OrderCreationTransaction은 멱등 Key를 선점해 기존 응답이면 바로 반환한다. 신규 주문은 거래 내 소유권·권역·활성 상품을 재검증하고 기존 inventory ID를 오름차순으로 잠근다. 잠금 후 서버 Clock의 시각과 최신 재고·권역·일자 용량을 조회하고 잠긴 후보로 AllocationService.choose()를 한 번 호출한다. 잠금 집합 외 후보가 발견되거나 권역이 바뀌면 롤백 후 재수집한다.

명시 기한은 현재 유효 여부를 검증하고 유지한다. 미지정 기한은 잠금 이후 당일·익일 비교로 정하며 롤백 후 재시도에서는 다시 정할 수 있다. 커밋 후에는 기한과 원래 응답을 멱등 기록으로 보존한다. 기존 생성 시각을 잠금 대기 전에 확보하고 expires_at을 정확히 600초 뒤로 저장한다. 만료에 도달한 미커밋 시도는 롤백한다. 이후 새 주문·품목 INSERT, 조건부 재고 UPDATE, HELD 저장, 응답 저장 및 커밋 순서다. 신규 주문·품목은 자기 거래에서 생성하는 행이므로 기존 주문에 대한 잠금 순서를 역전하지 않는다. 고객·상품 FK의 암묵 잠금 및 향후 마스터 변경 경로는 별도 통합 검증이 필요하다. 계획을 잠금 후 계산하므로 재고 락 보유 시간이 늘 수 있다. 비용과 지연은 측정 후 평가한다. 재고 조건부 UPDATE 0행은 정상 부족으로 처리한다.

### 4.2 결제/만료 경쟁과 시간 기준 (T-03)

Order 행을 `SELECT ... FOR UPDATE`로 잠근 뒤 상태와 실제 시각을 확인한다. 결제는 **Lock 획득 직후** `clock_timestamp()`로 판정한 시각이 `expires_at` 미만일 때만 진행한다. 요청 도착 시각 또는 트랜잭션 시작 시각(NOW/CURRENT_TIMESTAMP)은 기준으로 쓰지 않는다. 만료 스케줄러도 잠금 후 `>= expires_at` 및 PENDING을 재검증한다. 잠금 후 판정 시각을 결제 승인 기준으로 고정하는 것은 이번 합의의 구체화다. 유효 시간 내 판정된 결제는 이후 작업이 성공하면 만료 직후 커밋될 수 있다. 엄격한 커밋 마감 요구가 생기면 별도 정책이 필요하다.

```sql
SELECT * FROM orders WHERE id = :orderId FOR UPDATE;
SELECT clock_timestamp();
```

재고 확보가 충분해야 결제할 수 있으며, 실제 출고 용량은 결제에서 확보한다. 결제 단계에서는 주문 잠금을 획득한 뒤 서버가 결제 요청을 처리하는 기준 시각부터 피킹·포장 30분을 계산하고 출고 마감·도로 소요 시간·기존 배송 기한 및 용량을 재검증한다. 주문 계산에서는 결제 대기 10분을 일괄 가산하지 않는다. 예를 들어 17시 30분 주문을 17시 39분에 결제 처리하면 18시 9분 준비 완료이므로 18시 당일 출고 마감을 넘어 당일 출고 확정이 불가능하다. 기존 센터로 처리할 수 없는 수량은 기본 담당 센터를 우선해 여러 센터로 분할할 수 있다. 전량을 출고할 수 없으면 409와 재확인 안내만 반환한다. 확인하지 않은 대체 일정은 제시하지 않는다. 고객 동의 없이 납기/수량을 변경하지 않는다. 모의 결제 실패는 신규 용량·재할당·Key를 모두 롤백한다. 기존 권한은 이전 트랜잭션에서 이미 커밋되어 있으므로 유지된다. 실제 외부 PG의 승인·환불은 DB 롤백으로 되돌릴 수 없으므로 이 설계는 원격 결제에 그대로 적용하지 않는다.

**구현 순서** · READ_COMMITTED 단일 거래에서 멱등 키 선점 → 고객 소유 주문 잠금(대기 허용) → DB 시각 판정 → 상품 행 → 기존 및 후보 재고 → 날짜별 용량 → 활성 예약 순으로 잠근다. 종류별 ID 오름차순을 지킨다. 용량 잠금 후 후보를 다시 읽고 미잠금 행을 발견하면 거래를 취소한다. 일시적 충돌과 SQLSTATE 40P01만 롤백 후 10~40ms 무작위 대기로 총 3회까지 시도한다.

용량 조건부 증가 → 대체 재고 선점 및 원래 이동량 반환 → 모의 승인 → READY 배송 → 예약 및 주문 확정 → 멱등 응답 저장을 함께 커밋한다. 기존 주문·예약은 JDBC로만 읽고 변경하며 신규 배송·분할 예약과 멱등 기록은 JPA로 저장한다. 만료 작업만 SKIP LOCKED를 사용한다. 스케줄 실행 여부와 무관하게 만료 시각 이상이면 결제를 거부한다.

### 4.3 원자적 재할당 (T-04)

대체 출처 및 필요한 용량을 확보할 수 있을 때 기존 예약을 종료하고 새 예약을 생성한다. 기존 `priority_at`과 주문 만료 시간을 유지한다. 신규 확보를 우선하되 락은 업무 순서가 아닌 공통 정렬 순서로 미리 획득한다. 신규 확보 도중 부분 실패하여 기존 배정을 유지해야 한다면 해당 교체 시도에서 발생한 변경 전체를 롤백한다. 초기 구현에서는 모든 필요 행 잠금 및 사전 검증 후 성공 가능한 교체만 실행하며 예상치 못한 실패는 전체 트랜잭션을 롤백한다. 일시적인 초과 확보는 트랜잭션 내부에서만 허용하고 주문 합계는 최종 교체 수량 기준으로 검증한다. 후속 설계인 고객 간 교환은 두 주문을 잠그고 양쪽 납기·SKU·수량·교차 배송 부담을 검증하며 한쪽만 커밋하지 않는다. 순수 교환은 순증감량으로 처리해 불필요한 추가 재고 요구를 만들지 않는다.

### 4.4 정상/부족 입고 분기 (T-05)

- 정상 입고: 실제 수량이 현재 활성 예약량 이상이면 해당 출처 및 실물 재고·예약을 잠그고 수량 이전과 입고 종료만 수행한다. 고객의 확보량·Order 상태는 그대로이므로 Order Lock을 생략한다. 예약의 다른 상태 변경 경로는 출처 Lock 뒤 예약 상태/참조를 다시 확인해야 한다.
- 부족 입고: 관련 주문 ID를 잠금 없이 조회하고 정렬된 Order, OrderItem부터 잠근 다음 IncomingStock, Inventory, 용량, Reservation/Shipment 순서로 진행한다. 출처 잠금 후 예약 집합과 실제 부족 여부를 재확인한다. 사전 조회 이후 새로운 주문의 예약이 추가되었으면 부족한 상위 Lock을 역순으로 얻지 말고 전체 롤백 후 재수집한다.
- 정상 분기에서 잠금 후 부족을 발견하면 롤백 후 부족 분기로 새 트랜잭션을 시작한다. 종료된 입고에 다시 예약할 수 없게 상태 조건을 적용한다.
- 부족 입고는 `priority_at, id` 순서로 실제 수량을 배분한다. 부족분은 SHORTFALL로 보존하고 기존 READY 배송 및 미사용 출고 용량을 조정한다. 실제 수량 반영과 권한 전환은 원자적이다. 이후 재탐색은 별도 재시도 가능한 후속 작업으로 수행한다. SHORTFALL을 DB에서 다시 찾을 수 있게 하되 우선권 보장, 처리 대상 발견 주기 및 고객 응답 정책은 3-8/3-9에서 확정한다.

### 4.5 만료 스케줄러 (T-06)

```sql
SELECT id, expires_at FROM orders
WHERE status = 'PENDING' AND expires_at <= statement_timestamp()
  -- 다음 페이지에서는 (expires_at, id) > (:cursorExpiresAt, :cursorId) 추가
ORDER BY expires_at, id LIMIT :batchSize;
```

현재 만료 스케줄은 기본 활성화, 실행 종료 후 10초의 fixedDelay, 페이지당 최대 100건(설정 1~100), 한 번의 실행 최대 5페이지로 구성한다. 가득 찬 페이지는 즉시 다음 페이지로 진행한다. 최대 페이지에 도달하면 마지막 (expires_at, id) 커서를 다음 실행에 보존하며 빈 페이지 또는 미충족 페이지에서는 커서를 초기화하고 이번 실행을 끝낸다. 재기동하면 DB에서 처음부터 조회한다. 10초와 5페이지는 측정에 따라 조정할 초기값이며 유효기간을 바꾸지 않는다. 후보 조회는 기존 PENDING 부분 인덱스 형태와 statement_timestamp()를 사용하나 실제 실행계획은 미측정이다.

OrderExpirationScheduler에는 외부 트랜잭션을 두지 않는다. 각 ID를 별도 Spring 빈의 REQUIRES_NEW OrderExpirationTransaction.expire()에 전달한다. SELECT FOR UPDATE SKIP LOCKED로 실제 주문 락을 얻고 별도의 SELECT clock_timestamp()로 PENDING 및 now >= expires_at을 재검증한다. 이미 종료, 미도래, 잠김은 무변경이다. 주문 상품 ID순 → 실물 재고 ID순 → 예약 ID순으로 잠근다. 예약 집합·출처·상태를 다시 조회하고 HELD → EXPIRED 조건부 UPDATE의 RETURNING에서 실제 출처·수량·상태를 검증한다. 주문 내 반환량을 재고 ID별로 합산하여 reserved_quantity만 양수 및 충분한 기존 수량 조건으로 차감한다. 마지막으로 PENDING → EXPIRED 전이 성공을 확인한다. 주문 0개 확보도 만료한다. 미지원 활성 출처, 수량 불일치, 전이 실패는 해당 거래 전체 롤백 후 다음 후보 처리로 이어진다. 과거 기록, 실제 실물 수량, 출고 용량, 최초 응답 및 멱등 키는 유지한다. 만료 경로의 조건부 상태 변경에는 JDBC를 사용하고 해당 주문·예약을 JPA 관리 객체로 함께 로드하지 않는다.

## 5. 동시성 제어 (T-07)

| 보호 대상 | 방식 | 보장하려는 규칙 |
|---|---|---|
| Order | 비관적 행 Lock | 결제/만료/취소/출고/배송완료 직렬화 |
| OrderItem | 비관적 행 Lock | 활성 확보 + 출고 수량이 유효 주문량을 초과하지 않음 |
| IncomingStock | 조건부 UPDATE 및 필요 시 행 Lock | 예정 수량 초과 및 종료 건 예약 방지 |
| Inventory | 조건부 UPDATE 및 필요 시 행 Lock | 가용 수량 초과 예약·음수 재고 방지 |
| WarehouseCapacity | 조건부 UPDATE 및 필요 시 행 Lock | 날짜별 한도 초과 방지 |
| Reservation/Shipment | 상위 Lock + 상태 재검증/행 Lock | 중복 해제·출고·전이 방지 |
| idempotency_keys | UNIQUE + INSERT | 동일 업무 요청 중복 실행 방지 |

```sql
-- 양수 quantity를 서비스에서 검증
UPDATE inventory
SET reserved_quantity = reserved_quantity + :quantity
WHERE id = :id AND physical_quantity - reserved_quantity >= :quantity;

UPDATE incoming_stocks
SET reserved_quantity = reserved_quantity + :quantity
WHERE id = :id AND status IN ('SCHEDULED','DELAYED')
  AND expected_quantity - reserved_quantity >= :quantity;

UPDATE warehouse_capacities
SET allocated_capacity = allocated_capacity + :quantity
WHERE id = :id AND capacity - allocated_capacity >= :quantity;

-- 출고: 확보된 유효 예약에 대해서만 실행
UPDATE inventory
SET physical_quantity = physical_quantity - :quantity,
    reserved_quantity = reserved_quantity - :quantity
WHERE id = :id AND reserved_quantity >= :quantity
  AND physical_quantity >= :quantity;
```

1행 변경은 성공, 0행은 조건 불충족 또는 대상 부재다. 단일 행 UPDATE도 행 Lock을 획득한다. Read Committed에서 경쟁 갱신 후 조건이 재평가되므로 조회 시점의 재고에 의존하지 않는다. 해제도 활성 상태 검증과 수량 하한 조건을 적용한다. 출고 용량은 이미 사용한 양을 포함하므로 출고 후 감소시키지 않는다. CHECK는 최종 한 행의 값에 대한 최후 안전장치이며 여러 행 합계 및 갱신 손실을 막지 않는다.

### 5.1 공통 Lock 순서 (T-08)

```text
Idempotency-Key (외부 요청 1개)
  -> Order (여러 건이면 ID 오름차순)
  -> OrderItem (ID 오름차순)
  -> IncomingStock (ID 오름차순)
  -> Inventory (ID 오름차순)
  -> WarehouseCapacity (ID 오름차순)
  -> Reservation (ID 오름차순)
  -> Shipment (ID 오름차순)
```

동일 업무에서 필요 없는 단계는 생략 가능하나 후순위 Lock 획득 뒤 선순위로 되돌아가지 않는다. 정상 입고처럼 Order를 생략하는 경로는 주문/예약 권리의 변경 없이 출처 이전만 수행하고, 상위 Lock을 추가로 요구하게 되면 롤백 후 재시작한다. 모든 예약량·상태 변경은 공통 규칙과 출처/예약 검증을 준수한다.

**구현 보완 기준:** 대체 후보를 포함하여 변경 가능성이 있는 행을 제한된 집합으로 먼저 결정하고, 필요한 행 Lock을 테이블별·ID별 정렬 순서로 획득한다. 그 뒤 조건부 UPDATE를 수행하므로 B센터 먼저 확보라는 업무 순서가 실제 락 순서를 바꾸지 않는다. JPA flush 시점, FK의 암묵적 Lock, 신규 행 INSERT 및 참조 행 잠금도 고려한다. 신규 Order/Shipment 등 같은 거래가 생성한 행과 기존 행을 구분한다. 신규 inventory/capacity 자연키 경쟁은 UNIQUE를 이용한 안전한 생성과 정렬된 순서로 처리한다. 반복해서 더 낮은 ID를 추가 잠그지 않는다. 선잠금은 불필요한 행까지 잠글 수 있으므로 후보 제한 및 실제 테스트가 필요하다. 이 원칙은 데드락 발생 가능성을 줄이지 제거하지는 않는다.

정상 입고와 취소/결제의 충돌에서 상위 서비스가 먼저 읽은 Reservation 출처는 더 이상 유효하지 않을 수 있다. 출처/예약 잠금 후 재검증하며 다른 출처로 전환되었거나 잠금 집합이 바뀌었다면 전체 트랜잭션 재시작으로 처리한다. 예약을 새로 생성하는 부족 입고는 OrderItem Lock도 유지한다. 정확한 SQL 실행 순서는 구현·통합 테스트에서 검증한다.

### 5.2 데드락 및 재시도 (T-09)

PostgreSQL이 deadlock을 감지하면 충돌 트랜잭션 중 하나를 실패 처리한다(SQLSTATE 40P01). 일반 트랜잭션에서는 이후 SQL을 계속 실행할 수 없으므로 전체 롤백 후 새로운 트랜잭션으로 업무를 재시도한다. SQL 하나만 재호출하지 않는다. 일시적 Lock timeout(예: 55P03) 및 직렬화 실패(40001, 발생 시)는 구분하여 제한적 재시도 대상으로 검토한다. 실제 재고 부족, 만료, 유효하지 않은 요청, 멱등성 hash 불일치는 자동 DB 재시도 대상이 아니다.

초기 최대 추가 재시도 2회(최초 포함 3회), 짧은 backoff+jitter(정확한 시간은 미정). 재시도 wrapper는 트랜잭션 바깥에서 실행하며, 이전 트랜잭션의 완전 롤백 후 새 거래를 시작한다. 재시도마다 후보·상태·시각을 다시 검증한다. 응답 유실 등 커밋 결과가 불확실하면 동일 Key로 조회/재전송해 중복 실행을 방지한다. 재시도 소진 시 503 등 계약된 일시 오류를 응답하고 내부 원인을 로깅한다.

## 6. JPA/JDBC 및 서비스 경계

Inventory, IncomingStock 수량, WarehouseCapacity처럼 직접 조건부 UPDATE를 수행하는 대상은 조회도 JDBC로 일관되게 처리하는 것을 기본으로 한다. JPA로 조회한 동일 행을 JDBC로 갱신하면 영속성 컨텍스트가 자동으로 갱신되지 않는다. stale 상태에서 후속 flush가 발생하면 값을 덮어쓸 위험도 있다. 나머지 Order 등의 ORM 관리에는 JPA를 사용하고, 같은 DataSource와 적절한 트랜잭션 매니저/연결 관리로 원자성을 확보한다. FK가 신규 JPA 행을 참조해야 하는 JDBC INSERT 전에 필요한 flush를 명시하고, flush가 곧 commit은 아님을 확인한다. Spring 트랜잭션 밖에서 비동기 호출로 DB 변경을 분리하지 않는다.

OrderService가 주문/배송/재할당의 상위 업무 흐름을 조율하고 하위 서비스는 OrderService를 역호출하지 않는다. 입고 진입점과 만료 Scheduler는 상위 조율 경로를 호출하며 구체적인 소속과 메서드 배치는 구현에서 순환 의존 없이 결정한다. 실제 원격 PG/TMS 또는 신뢰성 있는 알림이 추가될 때 Outbox/보상/외부 멱등성 등을 검토한다. Outbox는 단일 DB 내부의 원자적 업무 처리를 대체하는 수단이 아니다.

## 7. 검증 계획 및 주문 생성 검증 결과

2026년 12월 22일 주문 생성 및 할당 개선 단계에서 30개 재고에 100개 단건 요청, 동일 Key 동시 2회, 2개 재고 행 경쟁, 중간 실패 및 SQLSTATE 40P01 주입 후 거래 재시도, JPA와 JDBC의 혼합 롤백을 검증했다. 기한·희소 상품 반례도 확인했다. 후속 계약에서 잠금 대기 중 오늘 재고 소진 시 미지정은 익일 전량 확보, 명시는 당일 부족으로 검증했다. 만료 거래, 반환 정합성, 독립 거래 경쟁과 페이지·커서, 자동 스케줄도 검증했다. 실제 교착 순환은 미검증이며 40P01은 트리거로 주입했다. 정량 결과는 [README 검증 결과](../../README.md#주문-경쟁-검증)를 참조한다. 모의 결제와 만료 경합 및 복수 센터 재할당은 [결제 검증](../../README.md#모의-결제-검증)에 정리했다. 외부 PG 연동은 후속 범위다.

| 검증 시나리오 | 기대 결과 |
|---|---|
| 30개 재고에 동시 100개 단건 요청 | 실제 확보 30, 미확보 70, 예약 합계 30, 음수 없음 |
| 동일 Key 동시 2회 주문 생성 | 주문 1건, 동일 응답; 다른 hash는 409 |
| 동일 Key로 다른 대상 ID 요청 | 409; 다른 요청자·업무 Key는 독립 |
| Key INSERT 후 장애 / 커밋 후 응답 유실 | 롤백 후 재시도 가능 / 기존 응답 반환 |
| 일부 확보 후 재고 부족 / DB 오류 | 성공분 커밋 / 전체 롤백 |
| 10개 주문에 다른 센터의 6+5 확보 경쟁 | 합계 10 이하 |
| 결제 vs 만료, Lock 획득이 만료 이후 | 하나의 전이만 성공; 만료 후 결제 거절 |
| 용량 1,000에 동시 결제 | allocated_capacity 한도 이하; 출고 후에도 소비량 유지 |
| 대체 확보 실패 / 모의 결제 실패 | 기존 유효 예약·만료·출고 용량 보존 |
| 정상 입고 vs 취소/결제 | 출처 이전 후 합계 일치, 이중 해제 없음 |
| 부족 입고 vs 신규 예약/취소 | 우선권 보존, 신규 주문 집합 재검증, 부족분 분리 |
| 교착 유발 후 재시도 | 전체 거래 롤백 후 새 거래; 중복 Key/주문 없음 |
| 만료 후보 100건 중 1건 실패 / 스케줄러 중복 실행 | 해당 건만 실패, 나머지 처리, 중복 반환 없음 |
| 출고/배송 완료 중복 요청 및 부분 취소 | 중복 차감 없음, 유효 수량 전부 배송 전 DELIVERED 금지 |
| JPA Order + JDBC 재고 변경 후 강제 예외 | 두 모듈 및 Key 모두 롤백 |

JUnit/Testcontainers PostgreSQL, 실제 Flyway 스키마, 동시 요청 동기화(CountDownLatch 등), 장애 주입 및 EXPLAIN ANALYZE를 사용해 확인한다. 부분 성공을 201 응답 수로 판정하지 않고 실제 확보량을 집계한다. 락 대기·재시도·P95/P99·TPS·DB 오류율을 측정한 뒤 거래 범위/후보 수를 조정한다.

## 8. 남은 사항 및 의사결정 요약

- 3-6/3-7은 논리 기준안 완료. API 명세 세부 필드, 리소스 소유권, 오류 코드와 업무 트랜잭션은 후속 검토할 보완안이다. 로컬 인증 및 역할 경계는 구현했다.
- 3-8: 후보 순위 재계산, 부족분의 복수 센터 분할, 출고일과 납기 산정, 부족분 탐색·고객 간 교환, 가중치 및 안전재고.
- 3-9: 고객 동의/미응답, 입고 지연·부족 후속 작업의 재개 및 기아 방지, 운송 중단/검수/반품/환불, 결제·외부 시스템 범위.
- 3-10: 구현 순서, 구체적인 수용 테스트, 트랜잭션/SQL 검증 및 성능 실험 계획.
- 기존 문서에서 예약 만료가 Reservation 필드로 표시된 예시는 Order.expiresAt으로 통일한다. 기존 11개 테이블 정의는 멱등성 테이블 추가로 갱신한다. 현재 기준은 구현 성과나 실제 성능 보장을 주장하지 않는다.
