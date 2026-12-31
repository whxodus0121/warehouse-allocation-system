# 다중 물류센터 주문·재고 할당 시스템 — API 및 트랜잭션 설계

> **후속 결정** · 임시 예약은 최초 주문 생성부터 10분이다. 결제 시 기존 배정 중 출고 가능한 수량을 유지하고 부족분은 여러 적격 센터로 분할할 수 있다. 이 문서의 초안과 충돌할 경우 [3-8~3-10 최신 기준](allocation-recovery-test-plan.md)을 적용한다.

> 상세 설계 3-6, 3-7 · 현재 API와 후속 설계

## 1. 범위와 이전 설계와의 관계

[클래스](class-design.md)와 [DB 상태 전이](db-state-design.md)를 기준으로 현재 계약과 거래 경계를 설명한다. 외부 결제망과 운송 시스템은 연동하지 않는다. [실행 예제](#10-로컬-실행)는 로컬 계정과 합성 데이터를 사용한다.

- 주문 생성과 임시 예약은 단일 API·단일 쓰기 트랜잭션으로 처리한다. 재고 부족은 정상적인 부분 성공으로 기록하고 시스템 오류는 전체 롤백한다.
- 주문 단위 만료(개별 예약 타이머 없음), 기존 예약 우선권, 결제 시 출고 용량 실제 확보, 재할당 시 원자적 교체를 유지한다.
- V1의 13개 테이블에 멱등 키와 배송 권역이 포함된다. V2는 재할당 작업을 추가한다. 별도 할당 계획·재고 이력·ShipmentItem 테이블은 두지 않는다.
- 이 문서의 보존 기간 7일, 만료 조회 100건, 재시도 2회 추가는 초기 설계 설정값이며 성능 또는 운영 통계로 검증된 수치가 아니다. 임시 예약 유효시간은 최초 주문 생성부터 10분(600초)으로 확정했다.

## 2. API 계약

기본 경로 `/api/v1`, JSON 요청/응답. 인증된 요청자 정보와 리소스 소유권을 서버에서 확인한다. Controller는 DTO·입력 검증·응답 변환, Service는 업무 검증·상태 변경·트랜잭션, Repository는 데이터 접근을 담당한다. Entity를 그대로 노출하지 않는다. 결제·취소·입고·출고는 업무 요청이지 임의의 상태 PATCH가 아니다.

| Method / 경로 (기본 경로 생략) | 역할 | 성공 응답 | 멱등성 Key |
|---|---|---|---|
| POST /orders | 주문서 진입 및 임시 확보 | 201 + 주문 및 부족량 | 필수 |
| POST /orders/{orderId}/payments | 모의 결제, 용량 확보, 주문 확정 | 200 + 확정 결과 | 필수 |
| POST /orders/{orderId}/cancellations | 전량/부분 취소 요청 | 200, 출고분 포함 시 409 | 필수 |
| POST /incoming-stocks/{id}/receive | 정상 입고 또는 부족 배분과 복구 작업 등록 | 200 | 필수 |
| POST /shipments/{id}/dispatch | 실물 반출 및 재고 차감 | 200 | 필수 |
| POST /shipments/{id}/deliver | 배송 완료 및 주문 상태 갱신 | 200 | 필수 |

### 로컬 인증 API

| 요청 | 동작 |
|---|---|
| `GET /csrf` | 익명 접근 가능. 응답의 headerName과 token을 사용하고 쿠키를 유지한다 |
| `POST /api/v1/auth/login` | CSRF 헤더와 `application/x-www-form-urlencoded`의 username, password로 로그인한다. 성공 시 200과 username, role, customerId를 반환한다. 운영자의 customerId는 null이다 |
| `GET /api/v1/auth/me` | 인증된 세션의 같은 사용자 정보를 반환한다 |
| `POST /api/v1/auth/logout` | CSRF 검증 후 서버 세션을 무효화하고 JSESSIONID 쿠키를 삭제한다. 응답은 204다 |

로그인 성공 후 변경된 세션 ID로 CSRF 토큰을 다시 받는다. 로그아웃 후에는 익명 토큰부터 다시 받는다. 잘못된 자격 증명과 미인증 요청은 401, 권한 부족 및 CSRF 오류는 403이다. 미인증 POST도 CSRF 검증을 먼저 통과해야 한다. 고객 부재는 세션 폐기와 401, 조회 장애는 503으로 구분한다. 비활성 30분과 주문 만료 10분은 서로 독립적이다.

고객은 본인 배송지로 주문하고 본인 주문만 결제·취소한다. 입고·출고·배송 완료는 운영자 전용이다. 변경 요청에는 세션과 CSRF 토큰을 사용한다. [로컬 계정과 데이터](allocation-recovery-test-plan.md#현재-로컬-기반-구현)를 참조한다.

주문 목록·상세 GET, 입고 지연 등록, 고객의 납기 변경 동의, 운송 중단·회수, 외부 결제 원장은 후속 범위다. 아래에서 이 흐름을 언급하는 부분은 설계 대안이다.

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

고객 ID, 상품 단가, 주문 합계, 배송 가능 여부는 서버에서 확인·계산한다. 주소는 소유권 검증 후 스냅샷으로 저장한다. 선택 기한은 `deliveryDeadline`으로 받는다. 아래 응답은 단가 2,500원인 상품을 가정한다.

```json
{
  "orderId": 1001,
  "status": "PENDING",
  "expiresAt": "2026-12-16T06:15:00Z",
  "deliveryDeadline": "2026-12-16T11:00:00Z", "totalAmount": 25000.00, "paymentAvailable": false,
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
- Location은 주문 식별 경로다. POST 생성 및 내부 만료·실물/예정 예약 해제를 구현했다. GET 조회 및 납기 변경은 후속 범위다.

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

전량 취소도 남은 상품별 수량을 모두 명시한다. 중복 품목·양수가 아닌 수량은 400, 타인 주문은 404, 초과 수량 또는 출고분을 포함한 요청은 409로 전체 거부한다. 취소 금액은 주문 당시 단가로 계산한다. 응답은 `orderId`, `status`, `cancelledAmount`, `refundAmount`를 포함한다. 결제 전 환불액은 0이고 결제 후에는 모의 환불만 계산한다. 운송 중단과 검수 후 반환은 후속 설계다.

출고와 배송 완료는 본문 없이 호출한다. 성공 시 `shipmentId`, `orderId`, 배송 `status`, `orderStatus`를 반환한다. 세 요청 모두 CSRF 토큰과 Idempotency-Key가 필요하다. 주체와 작업별로 키를 구분하며 동일 요청은 저장된 응답을 반환하고 같은 키의 다른 요청은 409로 거부한다. 출고는 READY 배송의 확정 예약과 예정일 용량을 확인하고 입고 전 물량이 섞여 있으면 전체를 거부한다.

출고는 모든 대상 행을 잠근 뒤 PostgreSQL `clock_timestamp()`를 한 번 읽는다. Asia/Seoul 날짜가 `scheduled_shipping_date`보다 이르거나 늦으면 409(`DISPATCH_DATE_MISMATCH`)로 거부하고 새 멱등 키를 포함한 거래 전체를 롤백한다. 성공한 동일 키의 응답 재사용과 배송 완료에는 날짜 제한이 없다. 일정 변경과 다른 날짜의 용량 재확보는 후속 과제다.

```http
POST /api/v1/incoming-stocks/201/receive
Idempotency-Key: receive-201-001
```

```json
{"receivedQuantity": 70}
```

`receivedQuantity`는 검수된 실제 입고 수량(0 이상)이며 하나의 입고 건은 한 번만 완료된다. 예정 수량과 실제 수량을 따로 보존한다. `delay` 요청의 새 예정 시각, `dispatch`/`deliver`의 완료 시각 및 요청자 검증은 업무 상태에 맞춰 적용한다. 시각은 ISO 8601 offset 포함 값으로 교환하고 업무 날짜는 Asia/Seoul 기준 DATE를 사용한다.

### 2.3 오류 및 입력 검증

Bean Validation으로 필수 값·범위·형식을 검증하고, Service에서 중복 상품·소유권·유효 상품·상태 전이·수량·만료를 검증한다. 중복 상품 행은 초기 계약에서 거절한다. `@RestControllerAdvice`가 업무 예외를 공통 응답으로 매핑한다.

| HTTP | 예시 업무 코드 |
|---|---|
| 400 | INVALID_REQUEST (형식/수량 오류) |
| 401/403 | UNAUTHENTICATED / FORBIDDEN |
| 404 | RESOURCE_NOT_FOUND |
| 409 | ORDER_EXPIRED, INSUFFICIENT_RESERVATION, CAPACITY_UNAVAILABLE, INVALID_STATE, IDEMPOTENCY_KEY_CONFLICT, PAYMENT_FAILED, DISPATCH_DATE_MISMATCH |
| 503 | TEMPORARY_CONFLICT, CUSTOMER_LOOKUP_UNAVAILABLE |
| 500 | INTERNAL_ERROR (예상하지 못한 장애) |

```json
{"code":"CAPACITY_UNAVAILABLE","message":"기존 배송 기한에 출고할 용량이 부족합니다.","requestId":"trace-123"}
```

409는 업무 상태와의 충돌을 표현한다. 주문 목록 페이지네이션은 후속 설계다. 내부 SQL 오류·개인정보는 응답 및 로그에 노출하지 않는다.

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

실제 제약은 V1을 참조한다. `requester_id`는 인증된 고객/운영자 등 유형까지 포함한 안정적 식별자, `operation`은 정규화한 업무 이름이다. `request_hash`는 메서드·대상 리소스 ID·의미상 동일하게 정규화한 요청 DTO의 SHA-256 등으로 생성한다. 같은 업무의 다른 주문/입고 건에 동일 Key를 재사용하면 hash 불일치로 거절한다. 요청 내용 정규화 규칙 및 응답 보안/크기는 구현에서 검증한다.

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

보존 7일은 초기 설정값. 만료 후 정리된 Key의 주문 생성은 신규 주문으로 취급한다(오래된 재전송과 재주문을 구분할 수 없음). 결제·입고·출고 등 단회 업무는 상태 검증으로도 중복 실행을 막는다. 부분 취소는 Key 보존 기간 이후 동일 요청임을 구분할 수 없으므로 잔여 취소량을 검증하되 별개의 취소로 처리될 수 있음을 계약에 명시한다. 만료 Key 삭제는 후속 배치 설계다. 미완료 Key만 별도 커밋하는 방식은 사용하지 않는다.

**현재 구현** — 고객 유형과 ID(`CUSTOMER:<id>`), 업무명 `CREATE_ORDER`, 키로 요청 처리권을 구분한다. SHA-256 입력은 메서드·경로·주소 ID·정규화된 기한(생략 표식 포함)·상품 ID 순으로 정렬한 상품/수량이다. 순서가 다른 동일 품목은 같은 요청으로 처리한다. 응답 DTO를 동일 쓰기 거래에서 JSON으로 직렬화해 HTTP 상태·본문·Location을 보관한다. 7일 만료 필드를 저장하며 정리 스케줄러는 아직 없다. 유효한 재전송은 기존 응답을 재사용한다.

## 4. 트랜잭션 경계 (T-02~T-06)

PostgreSQL READ COMMITTED에서 JPA와 JDBC가 같은 DataSource와 쓰기 거래에 참여한다. HTTP 서비스는 거래 밖에서 요청을 정규화하고 재시도를 조율한다. 별도 빈의 `@Transactional` 메서드를 호출할 때마다 거래가 시작되며 프록시가 커밋한 뒤 호출자에게 반환한다. `saveAndFlush`는 SQL을 실행해도 독립 커밋하지 않는다.

| 업무 | 하나의 커밋 단위 | 업무 실패 처리 |
|---|---|---|
| 주문 생성 | Key + Order/OrderItem 생성 + 임시 예약 및 재고 갱신 + 응답 | 재고 부족은 부분 성공 커밋; DB 오류는 전체 롤백 |
| 결제 | Key + Order 검증 + 용량 확보 + 필요시 재할당 + 모의 결제 + 예약/배송/주문 확정 + 응답 | 실패 시 기존 임시 예약 및 만료 시각 유지 |
| 취소 | Key + 주문/예약 상태 및 취소량 + 미출고 재고/용량 반환 + 모의 환불 | 이미 출고된 물품은 회수 전 반환 금지 |
| 예약 만료 | 주문 1건 + 모든 미결제 예약 해제 + EXPIRED | 한 주문의 실패는 다른 주문에 전파하지 않음 |
| 정상 입고 | Key + 실물 수량 반영 + 예약 출처 이전 + 입고 건 종료 + 응답 | 오류 시 전체 롤백 |
| 부족 입고 | Key + 우선순위 배분 + 실물 반영 + 부족 예약/용량/배송 조정 + 작업 등록 + 입고 종료 + 응답 | 작업 등록까지 원자적 커밋. 대체재고 탐색은 별도 거래 |
| 재할당 | 주문/관련 예약 검증 + 신규 출처 및 필요한 용량 확보 + 기존 출처 및 미사용 용량 해제 + 배송 계획 수정 | 실패 시 기존 유효 권한 보존 |
| 출고 | Key + 유효 확정 예약/용량 확인 + physical/reserved 차감 + SHIPPED 전이 + Order 갱신 | 중간 실패 전체 롤백 |
| 배송 완료 | Key + Shipment 완료 + 모든 유효 주문량 배송 확인 및 Order 갱신 | 일부 배송 완료만으로 주문 DELIVERED 금지 |

### 4.1 주문 생성과 경쟁 시 대체 후보 (T-02)

```mermaid
sequenceDiagram
    participant S as OrderService
    participant T as OrderCreationTransaction
    participant DB as PostgreSQL
    participant A as AllocationService
    participant R as ReservationService
    S->>DB: 배송 권역 및 실물 후보 ID 수집
    S->>T: create (쓰기 거래 시작)
    T->>DB: 멱등 키 선점
    alt 저장 응답 존재
        T-->>S: 일치하는 요청의 응답 재사용
    else 신규 요청
        T->>DB: 배송지와 상품 확인, 예정 및 실물 잠금
        T->>DB: 보호량과 용량을 포함한 후보 재조회
        T->>A: choose
        A-->>T: 배송 기한과 출처별 수량
        T->>DB: 주문과 품목 저장
        T->>R: hold
        R->>DB: 조건부 수량 변경과 HELD 저장
        T->>DB: 멱등 응답 저장
        T-->>S: 커밋 후 생성 응답
    end
```

상품별 독립 커밋은 락 유지 시간을 줄일 수 있지만 장애 후 미시도/실패/완료를 구분하는 재개 모델이 필요하다. 주문 단위 커밋을 유지한다. 현재 OrderService는 쓰기 거래 밖에서 정규화·해시와 권역·상품별 inventory ID 수집만 수행한다. 재고량 및 날짜 용량이 0이라는 이유로 후보를 미리 제외하지 않는다. OrderCreationTransaction은 멱등 Key를 선점해 기존 응답이면 바로 반환한다. 신규 주문은 거래 내 소유권·권역·활성 상품을 재검증하고 권역·상품·일정에 맞는 입고 건부터 잠근 뒤 기존 inventory 행을 잠근다. 각각 ID 오름차순이다. 잠금 후 서버 Clock의 시각과 최신 재고·권역·일자 용량을 조회하고 잠긴 후보로 AllocationService.choose()를 한 번 호출한다. 잠금 집합 외 후보가 발견되거나 권역이 바뀌면 롤백 후 재수집한다.

명시 기한은 현재 유효 여부를 검증하고 유지한다. 미지정 기한은 잠금 이후 당일·익일 비교로 정하며 롤백 후 재시도에서는 다시 정할 수 있다. 커밋 후에는 기한과 원래 응답을 멱등 기록으로 보존한다. 기존 생성 시각을 잠금 대기 전에 확보하고 expires_at을 정확히 600초 뒤로 저장한다. 만료에 도달한 미커밋 시도는 롤백한다. 이후 새 주문·품목 INSERT, 조건부 재고 UPDATE, HELD 저장, 응답 저장 및 커밋 순서다. 신규 주문·품목은 자기 거래에서 생성하는 행이므로 기존 주문에 대한 잠금 순서를 역전하지 않는다. 고객·상품 FK의 암묵 잠금 및 향후 마스터 변경 경로는 별도 통합 검증이 필요하다. 계획을 잠금 후 계산하므로 재고 락 보유 시간이 늘 수 있다. 비용과 지연은 측정 후 평가한다. 재고 조건부 UPDATE 0행은 정상 부족으로 처리한다.

### 4.2 결제/만료 경쟁과 시간 기준 (T-03)

```mermaid
sequenceDiagram
    participant S as PaymentService
    participant T as PaymentTransaction
    participant DB as PostgreSQL
    participant P as PaymentPlanner
    participant M as MockPaymentProcessor
    S->>T: pay (쓰기 거래 시작)
    T->>DB: 멱등 선점 후 신규 요청의 본인 주문 잠금
    T->>DB: DB 현재 시각 조회
    alt 만료 또는 유효하지 않은 주문
        T-->>S: 거부 및 롤백
    else 유효한 주문
        T->>DB: 품목, 예정, 실물, 용량, 예약 순으로 잠금
        T->>P: plan (납기와 준비 시간 재검증)
        P-->>T: 유지 및 대체 수량
        T->>DB: 전량 확보 및 날짜별 용량 반영
        T->>M: approve
        T->>DB: 확정 상태와 READY 배송 및 응답 저장
        T-->>S: 커밋 후 반환
    end
```

신규 요청의 성공 경로를 중심으로 표시했다. 전량 확보 실패 또는 모의 승인 거절 시 거래 전체가 롤백된다.

Order 행을 `SELECT ... FOR UPDATE`로 잠근 뒤 상태와 실제 시각을 확인한다. 결제는 **Lock 획득 직후** `clock_timestamp()`로 판정한 시각이 `expires_at` 미만일 때만 진행한다. 요청 도착 시각 또는 트랜잭션 시작 시각(NOW/CURRENT_TIMESTAMP)은 기준으로 쓰지 않는다. 만료 스케줄러도 잠금 후 `>= expires_at` 및 PENDING을 재검증한다. 잠금 후 판정 시각을 결제 승인 기준으로 고정하는 것은 이번 합의의 구체화다. 유효 시간 내 판정된 결제는 이후 작업이 성공하면 만료 직후 커밋될 수 있다. 엄격한 커밋 마감 요구가 생기면 별도 정책이 필요하다.

```sql
SELECT * FROM orders WHERE id = :orderId FOR UPDATE;
SELECT clock_timestamp();
```

재고 확보가 충분해야 결제할 수 있으며, 실제 출고 용량은 결제에서 확보한다. 결제 단계에서는 주문 잠금을 획득한 뒤 서버가 결제 요청을 처리하는 기준 시각부터 피킹·포장 30분을 계산하고 출고 마감·도로 소요 시간·기존 배송 기한 및 용량을 재검증한다. 주문 계산에서는 결제 대기 10분을 일괄 가산하지 않는다. 예를 들어 17시 30분 주문을 17시 39분에 결제 처리하면 18시 9분 준비 완료이므로 18시 당일 출고 마감을 넘어 당일 출고 확정이 불가능하다. 기존 센터로 처리할 수 없는 수량은 기본 담당 센터를 우선해 여러 센터로 분할할 수 있다. 전량을 출고할 수 없으면 409와 재확인 안내만 반환한다. 확인하지 않은 대체 일정은 제시하지 않는다. 고객 동의 없이 납기/수량을 변경하지 않는다. 모의 결제 실패는 신규 용량·재할당·Key를 모두 롤백한다. 기존 권한은 이전 트랜잭션에서 이미 커밋되어 있으므로 유지된다. 실제 외부 PG의 승인·환불은 DB 롤백으로 되돌릴 수 없으므로 이 설계는 원격 결제에 그대로 적용하지 않는다.

**구현 순서** · READ_COMMITTED 단일 거래에서 멱등 키 선점 → 고객 소유 주문 잠금(대기 허용) → DB 시각 판정 → 주문 상품 행 → 기존 및 후보 입고 건 → 실물 재고 → 날짜별 용량 → 활성 예약 순으로 잠근다. 종류별 ID 오름차순을 지킨다. 용량 잠금 후 후보를 다시 읽고 미잠금 행을 발견하면 거래를 취소한다. 일시적 충돌과 SQLSTATE 40P01만 롤백 후 10~40ms 무작위 대기로 총 3회까지 시도한다.

용량 조건부 증가 → 대체 재고 선점 및 원래 이동량 반환 → 모의 승인 → READY 배송 → 예약 및 주문 확정 → 멱등 응답 저장을 함께 커밋한다. 기존 주문·예약은 JDBC로만 읽고 변경하며 신규 배송·분할 예약과 멱등 기록은 JPA로 저장한다. 만료 작업만 SKIP LOCKED를 사용한다. 스케줄 실행 여부와 무관하게 만료 시각 이상이면 결제를 거부한다.

### 4.3 원자적 재할당 (T-04)

대체 출처 및 필요한 용량을 확보할 수 있을 때 기존 예약을 종료하고 새 예약을 생성한다. 기존 `priority_at`과 주문 만료 시간을 유지한다. 신규 확보를 우선하되 락은 업무 순서가 아닌 공통 정렬 순서로 미리 획득한다. 신규 확보 도중 부분 실패하여 기존 배정을 유지해야 한다면 해당 교체 시도에서 발생한 변경 전체를 롤백한다. 초기 구현에서는 모든 필요 행 잠금 및 사전 검증 후 성공 가능한 교체만 실행하며 예상치 못한 실패는 전체 트랜잭션을 롤백한다. 일시적인 초과 확보는 트랜잭션 내부에서만 허용하고 주문 합계는 최종 교체 수량 기준으로 검증한다. 후속 설계인 고객 간 교환은 두 주문을 잠그고 양쪽 납기·SKU·수량·교차 배송 부담을 검증하며 한쪽만 커밋하지 않는다. 순수 교환은 순증감량으로 처리해 불필요한 추가 재고 요구를 만들지 않는다.

### 4.4 정상/부족 입고 분기 (T-05)

**현재 구현** · `POST /api/v1/incoming-stocks/{id}/receive`는 OPERATOR 권한과 CSRF 토큰, 멱등 키를 요구한다. 누락·음수·소수 수량은 400이다. 0도 검수가 끝난 실제 수량으로 허용한다. 정상 처리는 다음 순서로 진행한다.

1. `ReceiptService`는 경로와 검수 수량을 해시한다. `ReceiptTransaction`이 READ_COMMITTED 거래에서 운영자·RECEIVE_INCOMING_STOCK·키를 선점한다. 동일 요청은 보관된 HTTP 200 응답을 반환하고 같은 키의 다른 대상이나 수량은 409다.
2. 해당 입고 행을 FOR UPDATE로 잠그고 SCHEDULED 또는 DELAYED 상태인지 확인한다. 다른 키의 중복 입고는 종료 상태로 거부한다. 멱등 키 보존 기한이 지나도 종료 상태는 유지된다. 키만으로는 다른 키나 기록 삭제 후의 중복을 막을 수 없고, 상태만으로는 최초 응답을 재생할 수 없다. 실제 키 삭제 후 같은 요청은 409 INVALID_STATE로 거부한다.
3. 센터와 상품이 같은 실물 행을 확보한다. 최초 입고가 겹치면 사전 존재 조회만으로는 두 건 모두 미존재로 볼 수 있다. UNIQUE와 INSERT ON CONFLICT DO NOTHING으로 중복 생성을 차단하고, 다음 문장에서 실물 행을 다시 조회해 잠근다.
4. 해당 입고의 활성 예약만 ID 순으로 잠근다. 주문 상품과 연결된 배송은 읽기만 한다. 출처·상품·연결 배송의 센터와 주문·수량을 검증하고 HELD 및 CONFIRMED 합계와 입고 집계량을 대조한다. 불일치는 INVALID_STATE다. 검수량이 이 합계보다 작으면 아래 부족 입고 분기를 적용한다.
5. 실물과 예약 수량 증가 → 예약 행의 두 출처 열 동시 변경 → 입고 집계 초기화·실제 수량·시각·RECEIVED 기록 → 성공 응답 저장을 함께 커밋한다. 조건부 UPDATE와 변경 행 수는 상태·수량 불일치를 검출하며 CHECK는 음수·초과·출처 XOR을 강제한다. 여러 테이블의 합계와 부분 반영 방지는 잠금 후 재검증과 거래 경계가 담당한다. 실물 증가 조건에 기존 실물 예약량과 해당 실물의 HELD·CONFIRMED 합계가 같고 증가 후 수량이 INTEGER 상한 이내라는 검사를 포함한다. 기존 실물 예약량은 실물 수량 이하이고 이전량은 검수량 이하이므로 예약량 덧셈도 상한을 넘지 않는다.

**격리 수준과 잠금 후 재조회** · READ COMMITTED에서는 문장마다 새로 커밋된 값을 읽을 수 있다. 잠금 없는 조회만으로는 검증과 갱신 사이에 예약이 바뀐다. 반대로 거래 시작 시점의 스냅샷을 고정하면 대기 중 커밋된 실물 행을 같은 거래에서 다시 읽기 어렵다. 따라서 입고 건과 실물 행을 명시적으로 잠그고 다음 문장에서 예약을 대조한다. 신규 실물 행의 UNIQUE 충돌도 상대의 커밋을 기다릴 수 있다. INSERT가 0행을 반환해도 다음 SELECT FOR UPDATE에서 실제 행을 찾아야 한다.

**잠금 범위 선택** · 모든 연결 주문까지 잠그면 상태 검증은 단순해지지만 서로 다른 고객의 주문 처리를 함께 지연시킨다. 정상 입고는 권리의 출처만 바꾸고 주문 상태·확보량·배송·용량은 바꾸지 않으므로 주문 및 주문 상품 잠금을 생략했다. 전제는 모든 변경 경로가 입고 건을 실물과 예약보다 먼저 잠그는 것이다. 결제는 입고 잠금을 기다린 뒤 현재 실물 ID를 다시 모으고, 만료는 출처를 다시 조회한 뒤 실물과 예약을 잠근다. 주문·결제에서 잠그지 않은 후보를 발견하면 역순으로 잠그지 않고 전체 롤백 후 재시도한다. 만료에서 예상 밖의 변경이 남으면 해당 거래만 롤백하고 다음 순회에서 처리한다. 예를 들어 입고가 실물 행을 새로 만들면 대기 전에 모은 실물 ID에는 그 행이 없다. 결제·만료는 이때 예약의 현재 출처를 읽어 잠금 대상을 정한다. 신규 주문은 기존 ID 목록으로 잠근 뒤 최신 후보에 새 ID가 있으면 새 거래로 다시 시도한다.

**예약 출처 일괄 변경** · JOIN 결과에서 `ORDER BY r.id FOR UPDATE OF r`로 예약만 잠근다. 상품과 배송을 함께 잠그면 주문 상품을 이미 잠근 결제와 서로 기다릴 수 있다. `ReceiptRepository.transfer()`는 행별 저장 대신 한 UPDATE로 두 출처 열을 교체하고 변경 행 수를 검증한 예약 수와 비교한다. 입고 건 잠금과 예약 행 잠금이 대상 집합을 고정한다. 건수 비교만으로 같은 개수의 다른 행까지 구별할 수는 없다. 이 거래는 예약을 JDBC로만 읽고 쓰며 JPA로는 멱등 기록을 관리한다. 이미 읽은 Reservation 엔티티는 JDBC 갱신을 자동 반영하지 않으므로 이 경로에 함께 적재하지 않는다.

큰 입고 건은 한 번에 많은 예약을 잠그고 이전한다. 행을 묶음별로 먼저 커밋하면 장애 시 일부 예약만 전환될 수 있어 현재는 한 거래를 유지한다. 입고당 예약 수와 같은 센터·상품의 동시 요청 수에 따른 잠금 대기·보유 시간, 처리량과 롤백 비용은 미측정이다. 현재 활성 예약 전체를 Java 목록에 담아 검증하므로 메모리 사용량도 함께 측정한다. V1에 reservations.inventory_id 단독 인덱스가 없어 실물 집계 대조가 넓은 범위를 읽을 수 있다. 실행 계획과 실제 부하를 확인한 다음 인덱스, DB 내 집계 또는 같은 거래 안의 순차 조회를 비교한다.

#### 입고 거래 A와 작업별 복구 거래 B

- 정상 입고: 실제 수량이 현재 활성 예약량 이상이면 해당 출처 및 실물 재고·예약을 잠그고 수량 이전과 입고 종료만 수행한다. 고객의 확보량·Order 상태는 그대로이므로 Order Lock을 생략한다. 예약의 다른 상태 변경 경로는 출처 Lock 뒤 예약 상태/참조를 다시 확인해야 한다.
- 부족 입고: 관련 주문 ID를 잠금 없이 조회하고 정렬된 Order, OrderItem부터 잠근 다음 IncomingStock, Inventory, 용량, Reservation/Shipment 순서로 진행한다. 출처 잠금 후 예약 집합과 실제 부족 여부를 재확인한다. 사전 조회 이후 새로운 주문의 예약이 추가되었으면 부족한 상위 Lock을 역순으로 얻지 말고 전체 롤백 후 재수집한다.
- 정상 분기에서 잠금 후 부족을 발견하면 롤백 후 부족 분기로 새 트랜잭션을 시작한다. 종료된 입고에 다시 예약할 수 없게 상태 조건을 적용한다.
- 입고 건을 잠그기 전에 수량을 읽어 잠금 범위를 예측한다. 잠금 후 분기가 반대로 바뀐 경우에도 새 거래에서 다시 시작한다. 미결제 주문의 기한이 이미 지났다면 입고 거래를 롤백하고 기존 독립 만료 거래로 그 주문 전체를 정리한 뒤 재시도한다. 다른 출처의 반환을 현재 잠금 뒤에 추가하지 않는다. 만료 처리는 이후 입고의 성공 여부와 독립적이다.
- A는 정상 입고에서 기존 출처 일괄 이전을 사용한다. 부족 입고에서는 결제 완료 우선, 같은 상태는 priority_at, id 오름차순이다. SHORTFALL과 작업 등록, 미사용 용량 반환, 빈 배송 취소, RECEIVED 기록과 응답까지 한 번에 커밋한다. transferredQuantity는 실제 이전한 수량이다. HTTP 200은 입고가 끝났다는 의미이며 대체 확보의 성공까지 의미하지 않는다.
- B는 PENDING 작업을 잠금 없이 조회하고, 건별 REQUIRES_NEW에서 주문을 FOR UPDATE SKIP LOCKED로 얻는다. 상품 → 원본과 후보 입고 건 → 원센터를 포함한 실물 → 용량 → 대상 예약 → 필요한 READY 배송 → 해당 작업 순서로 잠근다. 여러 행은 각 종류별 ID 오름차순이다. 작업 행은 FOR UPDATE SKIP LOCKED로 상태·대상·시도 횟수·시각을 다시 검사한다. 작업부터 잠그면 만료가 주문을 쥔 채 작업을 기다릴 때 순환이 생길 수 있다.
- 기존 확보분은 유지한다. 부족 예약 한 건의 전량을 배송 기한 안에 확보할 때만 출처별 수량을 갱신한다. 미결제는 유효기간 안에서 HELD, 결제 완료는 용량을 확보하고 기존 READY를 재사용하거나 새로 생성해 CONFIRMED로 연결한다. 원본의 우선 시각과 주문 기한은 바꾸지 않는다. 부족 권리 종료와 작업 완료를 함께 커밋한다.
- 탐색 실패 때문에 물리적으로 끝난 입고까지 취소하지 않도록 두 거래를 분리했다. 그 대신 두 거래 사이에는 부족 권리가 남을 수 있다. 자원 대기는 다음 조회 시각만 연기한다. 오류가 나면 B를 롤백하고 별도 거래에서 작업 ID·기존 시도 횟수·PENDING·도래 시각을 조건으로 실패를 기록한다. 이미 종료되거나 다시 예약된 결과를 덮어쓰지 않는다. 상세 간격과 제한은 [복구 정책](allocation-recovery-test-plan.md#1719-작업-복구와-만료)을 따른다.

### 4.5 만료 스케줄러 (T-06)

```sql
SELECT id, expires_at FROM orders
WHERE status = 'PENDING' AND expires_at <= statement_timestamp()
  -- 다음 페이지에서는 (expires_at, id) > (:cursorExpiresAt, :cursorId) 추가
ORDER BY expires_at, id LIMIT :batchSize;
```

현재 만료 스케줄은 기본 활성화, 실행 종료 후 10초의 fixedDelay, 페이지당 최대 100건(설정 1~100), 한 번의 실행 최대 5페이지로 구성한다. 가득 찬 페이지는 즉시 다음 페이지로 진행한다. 최대 페이지에 도달하면 마지막 (expires_at, id) 커서를 다음 실행에 보존하며 빈 페이지 또는 미충족 페이지에서는 커서를 초기화하고 이번 실행을 끝낸다. 재기동하면 DB에서 처음부터 조회한다. 10초와 5페이지는 측정에 따라 조정할 초기값이며 유효기간을 바꾸지 않는다. 후보 조회는 기존 PENDING 부분 인덱스 형태와 statement_timestamp()를 사용하나 실제 실행계획은 미측정이다.

OrderExpirationScheduler에는 외부 트랜잭션을 두지 않는다. 각 ID를 별도 Spring 빈의 REQUIRES_NEW OrderExpirationTransaction.expire()에 전달한다. SELECT FOR UPDATE SKIP LOCKED로 실제 주문 락을 얻고 별도의 SELECT clock_timestamp()로 PENDING 및 now >= expires_at을 재검증한다. 이미 종료, 미도래, 잠김은 무변경이다. 주문 상품 ID순 → 입고 건 ID순 → 실물 재고 ID순 → 예약 ID순으로 잠근다. 예약 집합·출처·상태를 다시 조회하고 HELD → EXPIRED 조건부 UPDATE의 RETURNING에서 실제 출처·수량·상태를 검증한다. 주문 내 반환량을 출처 종류와 ID별로 합산하여 reserved_quantity만 양수 및 충분한 기존 수량 조건으로 차감한다. 마지막으로 PENDING → EXPIRED 전이 성공을 확인한다. 주문 0개 확보도 만료한다. 미지원 활성 출처, 수량 불일치, 전이 실패는 해당 거래 전체 롤백 후 다음 후보 처리로 이어진다. 과거 기록, 실제 실물 수량, 출고 용량, 최초 응답 및 멱등 키는 유지한다. 만료 경로의 조건부 상태 변경에는 JDBC를 사용하고 해당 주문·예약을 JPA 관리 객체로 함께 로드하지 않는다.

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
  -> ReallocationJob (복구 작업이 필요한 경우)
```

동일 업무에서 필요 없는 단계는 생략 가능하나 후순위 Lock 획득 뒤 선순위로 되돌아가지 않는다. 정상 입고처럼 Order를 생략하는 경로는 주문/예약 권리의 변경 없이 출처 이전만 수행하고, 상위 Lock을 추가로 요구하게 되면 롤백 후 재시작한다. 모든 예약량·상태 변경은 공통 규칙과 출처/예약 검증을 준수한다.

**구현 보완 기준:** 대체 후보를 포함하여 변경 가능성이 있는 행을 제한된 집합으로 먼저 결정하고, 필요한 행 Lock을 테이블별·ID별 정렬 순서로 획득한다. 그 뒤 조건부 UPDATE를 수행하므로 B센터 먼저 확보라는 업무 순서가 실제 락 순서를 바꾸지 않는다. JPA flush 시점, FK의 암묵적 Lock, 신규 행 INSERT 및 참조 행 잠금도 고려한다. 신규 Order/Shipment 등 같은 거래가 생성한 행과 기존 행을 구분한다. 신규 inventory/capacity 자연키 경쟁은 UNIQUE를 이용한 안전한 생성과 정렬된 순서로 처리한다. 반복해서 더 낮은 ID를 추가 잠그지 않는다. 선잠금은 불필요한 행까지 잠글 수 있으므로 후보 제한 및 실제 테스트가 필요하다. 이 원칙은 데드락 발생 가능성을 줄이지 제거하지는 않는다.

정상 입고와 결제가 겹치면 입고 잠금을 기다리기 전에 확인한 출처가 바뀔 수 있다. 실물 잠금 전 재조회로 반영 가능한 변경은 같은 거래에서 처리한다. 이후 잠금 집합 밖의 출처를 발견하면 롤백한다. FK 검사는 참조 대상에 추가 잠금을 요구할 수 있고, 신규 재고와 멱등 키의 UNIQUE 검사도 대기를 만든다. 현재 입고는 이미 잠근 실물 행을 참조하고 기존 주문 상품과 배송 참조는 바꾸지 않는다. 부족 입고는 주문부터 잠그며 취소도 주문부터 잠근다.

### 5.2 데드락 및 재시도 (T-09)

PostgreSQL이 deadlock을 감지하면 충돌 트랜잭션 중 하나를 실패 처리한다(SQLSTATE 40P01). 일반 트랜잭션에서는 이후 SQL을 계속 실행할 수 없으므로 전체 롤백 후 새로운 트랜잭션으로 업무를 재시도한다. SQL 하나만 재호출하지 않는다. 일시적 Lock timeout(예: 55P03) 및 직렬화 실패(40001, 발생 시)는 구분하여 제한적 재시도 대상으로 검토한다. 실제 재고 부족, 만료, 유효하지 않은 요청, 멱등성 hash 불일치는 자동 DB 재시도 대상이 아니다.

주문 생성·모의 결제·입고·취소·출고·배송 완료는 WriteSupport에서 일시적 충돌과 40P01에 한해 최초 포함 3회까지 시도한다. 롤백 후 거래 밖에서 10~40ms 무작위로 기다리고 다음 거래에서 다시 검증한다. 소진 시 503 TEMPORARY_CONFLICT를 반환한다. 응답 유실 등 커밋 결과가 불확실하면 같은 키로 재전송한다. 만료 실패 주문은 다음 순회에서 새 거래로 처리한다.

## 6. JPA/JDBC 및 서비스 경계

Inventory, IncomingStock 수량, WarehouseCapacity처럼 직접 조건부 UPDATE를 수행하는 대상은 조회도 JDBC로 일관되게 처리하는 것을 기본으로 한다. JPA로 조회한 동일 행을 JDBC로 갱신하면 영속성 컨텍스트가 자동으로 갱신되지 않는다. stale 상태에서 후속 flush가 발생하면 값을 덮어쓸 위험도 있다. 나머지 Order 등의 ORM 관리에는 JPA를 사용하고, 같은 DataSource와 적절한 트랜잭션 매니저/연결 관리로 원자성을 확보한다. FK가 신규 JPA 행을 참조해야 하는 JDBC INSERT 전에 필요한 flush를 명시하고, flush가 곧 commit은 아님을 확인한다. Spring 트랜잭션 밖에서 비동기 호출로 DB 변경을 분리하지 않는다.

주문 생성·결제·취소는 각각 OrderService, PaymentService, CancellationService가 진입점이다. 입고는 ReceiptService, 배송은 ShipmentService로 분리한다. 만료와 재할당 스케줄러는 대상 조회와 개별 처리 거래를 나눈다.

## 7. 검증 계획 및 주문 생성 검증 결과

2026년 12월 22일 주문 생성 및 할당 개선 단계에서 30개 재고에 100개 단건 요청, 동일 Key 동시 2회, 2개 재고 행 경쟁, 중간 실패 및 SQLSTATE 40P01 주입 후 거래 재시도, JPA와 JDBC의 혼합 롤백을 검증했다. 기한·희소 상품 반례도 확인했다. 후속 계약에서 잠금 대기 중 오늘 재고 소진 시 미지정은 익일 전량 확보, 명시는 당일 부족으로 검증했다. 만료 거래, 반환 정합성, 독립 거래 경쟁과 페이지·커서, 자동 스케줄도 검증했다. 당시 40P01은 트리거로 주입했다. 이후 [별도 장애 테스트](fault-recovery.md)에서 역순 잠금으로 실제 교착을 재현했다. 정량 결과는 [주문 경쟁 검증](allocation-recovery-test-plan.md#주문-경쟁-검증)를 참조한다. 모의 결제와 만료 경합 및 복수 센터 재할당은 [결제 검증](allocation-recovery-test-plan.md#모의-결제-검증)에 정리했다. 외부 PG 연동은 후속 범위다.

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

남은 범위는 지연 일정 변경, 고객 동의·미응답 처리, 운송 중단과 검수·반품, 실제 결제 연동이다. 만료 기준은 `Order.expiresAt` 하나로 관리한다.

## 9. 최소 모니터링

공개 health 정책을 유지한다. 로컬 metrics 목록과 상세 GET은 OPERATOR 세션에만 허용하며 기본 프로필에서는 노출하지 않는다. 환경, 설정값, 힙 덤프는 노출 대상에서 제외한다. [조회 예시와 지표 목록](#운영자-지표-조회)은 기존 Actuator와 Micrometer를 이용한다.

- **주문 생성**. HTTP 201에는 멱등 재생과 미확보도 포함된다. 신규 응답을 저장한 경로에서만 트랜잭션 동기화를 등록하고 커밋 후 실제 예약 결과를 전량·부분·미확보 중 하나로 센다. 결제나 이후 재할당에 따라 과거 값을 바꾸지 않는다. 커밋 직후 프로세스가 종료되면 누락될 수 있어 정산에는 DB를 사용한다.
- **즉시 재시도**. 주문·결제·취소·입고·출고·배송 완료의 공통 WriteSupport에서 대기까지 마친 뒤 추가 시도를 시작할 때마다 한 번 센다. 세 번째 시도도 재시도 가능한 오류로 끝나면 소진 한 번을 기록한다. 실패 후 인터럽트된 대기, 클라이언트 재전송과 재할당 큐의 예약 실행은 포함하지 않는다.
- **재할당**. 게이지 조회 시 PENDING과 FAILED만 단일 SQL로 집계한다. 완료 이력은 건수에 포함하지 않고 작업 객체를 로드하지 않는다. 동시 조회는 결과를 공유하며 5초 내에는 재조회하지 않는다. FAILED를 포함하므로 실행 계획에 따라 전체 테이블 스캔이 가능하다. 조회 실패는 0으로 오인하지 않도록 NaN으로 처리하며 다음 갱신 때 다시 시도한다.
- **경계**. 주문·고객·키를 태그로 사용하지 않는다. 카운터 기록 예외는 업무 결과와 분리한다. 카운터는 JVM별 휘발성 값이며 외부 저장소가 없다. 재기동 직후에는 DB 집계만 기존 상태를 다시 반영한다.

## 10. 로컬 실행

JDK 21과 Docker Compose를 사용할 수 있는 Docker 엔진이 필요하다. 저장소 루트의 PowerShell 7에서 개발 DB 및 계정 비밀번호를 입력한다.

```powershell
$env:POSTGRES_PASSWORD = Read-Host "개발 DB 비밀번호" -MaskInput
$env:DEV_CUSTOMER_PASSWORD = Read-Host "개발 고객 비밀번호" -MaskInput
$env:DEV_OPERATOR_PASSWORD = Read-Host "개발 운영자 비밀번호" -MaskInput
docker compose up -d --wait db
.\gradlew.bat bootRun --args='--spring.profiles.active=local'
```

- 개발 DB와 사용자 이름은 모두 `warehouse_dev`다. 기본 주소는 `127.0.0.1:5432`이며 포트를 변경할 때는 실행 전에 `POSTGRES_PORT`를 설정한다. 별도 개발 DB를 사용할 때는 `DB_URL`, `DB_USERNAME`을 지정한다.
- 최초 시드 적용은 `warehouse_dev`의 빈 업무 테이블에서만 허용된다. 기존 V1이 적용됐더라도 업무 데이터가 없다면 적재할 수 있다. 데이터가 존재하면 작업을 중단하므로 별도의 빈 개발 DB를 준비한다.
- 기존 볼륨을 재사용할 때는 최초 설정한 DB 비밀번호를 입력한다. 개발 시드가 적용된 DB는 `local` 프로필로 실행한다.
- 개발 계정 비밀번호는 서로 다르게 설정하고 각각 UTF-8 기준 12~72바이트를 사용한다. 고객 100명은 개발 테스트 편의를 위해 고객용 비밀번호를 공유한다. 운영자는 별도의 비밀번호를 사용한다. BCrypt 해시는 메모리에서 관리한다.
- 다른 터미널에서 `Invoke-RestMethod http://127.0.0.1:8080/actuator/health`를 실행해 `status`가 `UP`인지 확인한다.
- 종료할 때는 앱을 Ctrl+C로 중단하고 DB를 실행한 셸에서 `docker compose stop db`를 실행한다.

### 개발 계정 확인

고객 계정은 `customer001`~`customer100`이고, 고객 ID 1~100에 각각 매핑된다. 운영자 계정은 `operator`이며 고객 ID가 없다.

```powershell
$base = 'http://127.0.0.1:8080'
$credential = Get-Credential -UserName customer001 -Message "개발 고객 계정"
$guest = Invoke-RestMethod "$base/csrf" -SessionVariable authSession
Invoke-RestMethod "$base/api/v1/auth/login" -Method Post -WebSession $authSession `
    -Headers @{ $guest.headerName = $guest.token } -ContentType 'application/x-www-form-urlencoded' `
    -Body @{ username = $credential.UserName; password = $credential.GetNetworkCredential().Password }
$csrf = Invoke-RestMethod "$base/csrf" -WebSession $authSession
Invoke-RestMethod "$base/api/v1/auth/me" -WebSession $authSession
```

로그인 전후에 각각 `GET /csrf`를 호출한다. 로그인 성공 시 세션 ID가 바뀌며 로그인 전 토큰은 더 이상 사용할 수 없다. 이후 변경 요청에는 같은 세션(`-WebSession $authSession`)과 새 토큰을 사용한다. 주문·배송지는 CUSTOMER, 입고·출고는 OPERATOR 권한이 필요하다. 주문 생성 시 배송지 소유권을, 결제·취소 시 주문 소유권을 확인한다.

아래 주문 실험까지 **마친 뒤** `Invoke-RestMethod "$base/api/v1/auth/logout" -Method Post -WebSession $authSession -Headers @{ $csrf.headerName = $csrf.token }`으로 종료한다. 다음 로그인은 익명 토큰 발급부터 다시 시작한다. 비활성 세션은 30분 뒤 만료되며, 주문 결제 기한은 주문 생성 후 10분으로 유지된다.

[세션 인증과 주문 API 재측정](../benchmarks/order-api-load/session-auth/README.md)에서 Basic 기준선, 로그인 포함 여부와 단일 서버 제약을 비교한다.

서버 메모리 세션과 공유 비밀번호는 로컬 테스트 전용이다. HTTP Basic은 비활성화했다. `local` 프로필은 기본적으로 루프백 주소에서 실행된다. 기본 프로필에서는 개발 계정과 인증 확인 API가 비활성화되고 health 외 보호 경로는 차단된다. 운영 DB와 개발 DB를 분리한다.

### 운영자 지표 조회

`/actuator/health`는 공개한다. `local` 프로필에서만 운영자 세션으로 아래 GET 요청을 보낼 수 있다. 위 로그인 예시에서 계정을 `operator`로 바꾸고 운영자 비밀번호를 사용한다. 기본 프로필에서는 metrics를 공개하지 않는다.

```powershell
Invoke-RestMethod "$base/actuator/metrics" -WebSession $authSession
Invoke-RestMethod "$base/actuator/metrics/http.server.requests?tag=status:201" -WebSession $authSession
Invoke-RestMethod "$base/actuator/metrics/warehouse.orders.created?tag=allocation:full" -WebSession $authSession
Invoke-RestMethod "$base/actuator/metrics/warehouse.transaction.retries?tag=event:attempt" -WebSession $authSession
Invoke-RestMethod "$base/actuator/metrics/warehouse.reallocation.jobs?tag=status:PENDING" -WebSession $authSession
```

| 지표 | 해석 |
|---|---|
| `http.server.requests` | URI 패턴·메서드·상태 코드별 요청 수, 누적 시간 및 최대 시간 |
| `jvm.memory.used`, `jvm.gc.pause`, `process.cpu.usage` | 메모리 사용량, GC 일시 정지, JVM 프로세스 CPU 사용률 |
| `hikaricp.connections.active`, `.idle`, `.pending` | 대여 중·유휴 연결 수와 연결 대기 요청 수 |
| `warehouse.orders.created` | 신규 주문 커밋 시 실제 확보량 기준으로 full·partial·empty 중 하나를 증가 |
| `warehouse.transaction.retries` | attempt는 최초 호출 이후 추가 실행 횟수, exhausted는 재시도 한도 소진 요청 수 |
| `warehouse.reallocation.jobs` | DB의 PENDING·FAILED 건수. 조회 시 집계하고 최대 5초간 재사용 |

카운터와 일부 JVM 지표는 첫 이벤트 후 나타난다. JVM을 재시작하면 메모리 카운터가 초기화된다. [집계 방식과 한계](../design/api-transaction-design.md)를 참고한다.

### 주문 생성 요청

고객 계정으로 위에서 발급받은 CSRF 토큰과 세션을 사용한다. 새 개발 DB에서 `customer001`의 배송지 ID는 1이다.

```powershell
$key = [Guid]::NewGuid().ToString('N')
$headers = @{ 'Idempotency-Key' = $key }
$headers[$csrf.headerName] = $csrf.token
$body = @{ addressId = 1; items = @(@{ productId = 1; quantity = 2 }) } | ConvertTo-Json -Depth 4

$response = Invoke-WebRequest -Uri http://127.0.0.1:8080/api/v1/orders `
    -WebSession $authSession -Headers $headers -ContentType 'application/json' `
    -Method Post -Body $body
$response.StatusCode
$response.Headers.Location
$response.Content
```

201 응답에는 주문 ID, PENDING 상태, 만료 시각, 배송 기한, 서버 계산 금액, 품목별 요청·확보·부족량, 결제 가능 참고값이 포함된다. 재전송할 때 동일한 `$headers`와 `$body`를 사용하면 최초 상태·본문·Location을 재사용한다. 같은 키에 다른 요청은 409다. 별도의 신규 주문에는 새 키를 생성한다.

배송 기한을 선택하려면 요청에 ISO 8601 오프셋 포함 `deliveryDeadline`을 전달한다. 예를 들어 한국 시간 기준 현재 또는 다음 업무일 20시의 미래 시각이다. 이 구현의 업무일은 달력 날짜이며 휴일은 구분하지 않는다. 생략하면 아직 지나지 않은 당일·익일 20시의 계획을 모두 비교한다. 총 확보 수량 내림차순, 완전 확보 품목 수 내림차순, 비용 점수 오름차순, 예상 출고 건수 오름차순, 거리 합 오름차순, 빠른 기한 순으로 선택한다. 비용은 거리 합 + 20 × max(0, 예상 출고 건수 - 1)이다. 고객이 명시한 기한과 커밋된 주문의 기한은 유지한다. 미지정 기한은 잠금 이후 최신 후보를 사용해 결정하며 롤백 후 새 시도에서는 다시 선택할 수 있다.

주문 생성과 실물·예정 재고 임시 예약 및 만료 해제를 제공한다. Location은 생성된 주문의 식별 경로이며 GET 조회 API는 후속 구현이다. 최초 생성 시각부터 10분이 도래한 PENDING 주문은 자동 만료 대상이다. 주문 단계에서는 출고 용량을 계획에만 반영한다. 미결제 주문의 용량 선점을 줄이는 대신 결제 전 다른 주문이 용량을 확보하면 결제가 거부될 수 있다.

### 모의 결제 요청

`POST /api/v1/orders/{orderId}/payments`는 주문 소유 고객만 호출할 수 있다. 위 주문 응답과 같은 세션을 사용한다. 요청 본문은 비워 둔다. 서버가 주문 상품별 단가 스냅샷과 유효 수량으로 금액을 계산한다.

```powershell
$order = $response.Content | ConvertFrom-Json
$payHeaders = @{ 'Idempotency-Key' = [Guid]::NewGuid().ToString('N') }
$payHeaders[$csrf.headerName] = $csrf.token
Invoke-RestMethod -Uri "http://127.0.0.1:8080/api/v1/orders/$($order.orderId)/payments" `
    -Method Post `
    -WebSession $authSession -Headers $payHeaders
```

HTTP 200 응답 예시

```json
{"orderId":1001,"status":"CONFIRMED","amount":25000.00,"shipmentIds":[701,702]}
```

같은 주문과 결제 키로 다시 요청하면 최초 응답을 재사용한다. 같은 키로 다른 주문에 결제하거나 이미 확정한 주문을 다른 키로 결제하면 409다. 다른 고객의 주문은 404다. 재전송할 때는 위 예시의 키 생성 단계를 건너뛴다.

- 주문 행을 잠근 직후 DB 시각이 만료 시각보다 빨라야 한다. 스케줄러 지연으로 유효기간이 늘어나지 않는다. 기한 안에 판정했다면 커밋이 늦어져도 유효하다.
- 유효 수량 전부가 실물 또는 입고 예정분의 HELD 예약으로 확보되어야 한다. 기존 센터의 가능한 배정부터 유지한다. 남은 수량은 여러 적격 센터에 나눌 수 있다. 기본 담당 센터를 우선하고 기존 출고 그룹과 합배송할 때의 비용까지 비교한다. 전량 확보가 불가능하면 부분 결제 없이 거래를 취소한다.
- 센터·출고일별 용량을 상품 수량만큼 조건부 확보하고, 이동분만 재고 예약량을 조정한다. 모의 승인 후 같은 센터·날짜는 하나의 READY 배송으로 묶는다. 주문과 활성 예약을 CONFIRMED로 변경하고 응답까지 함께 커밋한다.
- 만료·예약 부족·배송 불가·모의 거절은 409다. 실패한 거래의 변경과 새 멱등 키를 롤백한다. 기존 예약의 우선권과 원래 만료 시각은 유지한다. 결제 시 실물 차감과 외부 PG 호출은 없다. 외부 승인에는 별도의 중복 방지와 보상 처리가 필요하다.

결제 단계에서는 주문 잠금을 획득한 뒤 서버가 결제 요청을 처리하는 기준 시각부터 피킹·포장 30분을 계산하고 출고 마감·도로 소요 시간·기존 배송 기한 및 용량을 재검증한다. 주문 계산에서는 결제 대기 10분을 일괄 가산하지 않는다. 예를 들어 17시 30분 주문을 17시 39분에 결제 처리하면 18시 9분 준비 완료이므로 18시 당일 출고 마감을 넘어 당일 출고 확정이 불가능하다.

주문 호출은 OrderController → OrderService(검증·후보 ID 수집·해시·재시도) → OrderCreationTransaction(멱등 선점·소유권/상품 재검증·재고 잠금·최신 후보 조회) → AllocationService.choose() → 신규 주문 및 HELD 예약 저장 → 멱등 응답 저장 → 커밋 순서다. 기존 Key 응답은 쓰기 거래의 선점 단계에서 바로 재사용한다.

### 취소와 배송 처리

세 경로 모두 POST 요청에 로그인 세션, CSRF 토큰과 `Idempotency-Key`가 필요하다. 성공 시 HTTP 200을 반환한다.

- CUSTOMER는 본인 주문의 `/api/v1/orders/{orderId}/cancellations`에 `{"items":[{"orderItemId":501,"quantity":3}]}`처럼 상품별 취소량을 보낸다. 전량 취소는 남은 수량을 모두 명시한다. 미확보분과 SHORTFALL부터 줄이고 실제 확보분에만 예약량과 미사용 용량을 반환한다. 결제 후에는 주문 당시 단가로 모의 환불액을 계산한다. 출고분 포함 시 요청 전체를 409로 거부한다.
- OPERATOR는 본문 없이 `/api/v1/shipments/{id}/dispatch`로 입고가 끝난 READY 배송을 반출한다. 서울 기준 예정 출고일 당일만 허용하며 이전·이후 요청은 HTTP 409(`DISPATCH_DATE_MISMATCH`)로 거부한다. 일정 변경과 다른 날짜의 용량 재확보는 지원하지 않는다. 실물 100개, 예약 30개에서 10개 출고 시 각각 90개와 20개가 되어 가용 70개는 유지된다. 이미 사용한 용량은 반환하지 않는다.
- OPERATOR의 `/api/v1/shipments/{id}/deliver`는 본문 없이 SHIPPED 배송을 완료한다. 재고는 다시 차감하지 않는다. 배송이 없는 부족분도 주문에 남으므로 상품별 유효 수량과 배송 완료량이 일치해야 주문이 완료된다. 잔여분을 취소해도 다시 판정한다.

### 입고 예정 재고와 정상 입고

실물은 실물 수량에서, 예정분은 입고 건별 예정 수량에서 각각 활성 예약량을 뺀다. 같은 센터·일정에서는 실물을 먼저 쓰고 부족분은 일찍 준비되는 입고 건부터 할당한다. 미래 시각이 있는 SCHEDULED와 DELAYED만 신규 할당 후보가 된다. 주문과 결제에서 검수·피킹·입고 여유 각 30분을 도착 예정 시각에 더하고, 출고 가능 시간과 운송 시간에 배송 여유 30분을 적용한다. READY 배송에 예정 예약이 연결돼도 실물 입고 전에는 출고할 수 없다.

운영자는 `POST /api/v1/incoming-stocks/{id}/receive`로 검수한 실제 수량을 기록한다. **입고 건을 한 번만 완료하는 쓰기 요청**이다. 아래 예시의 ID와 수량은 검수할 개발 데이터에 맞춘다.

```powershell
$operator = Get-Credential -UserName operator -Message "개발 운영자 계정"
$base = 'http://127.0.0.1:8080'
$guest = Invoke-RestMethod "$base/csrf" -SessionVariable operatorSession
Invoke-RestMethod "$base/api/v1/auth/login" -Method Post -WebSession $operatorSession `
    -Headers @{ $guest.headerName = $guest.token } -ContentType 'application/x-www-form-urlencoded' `
    -Body @{ username = $operator.UserName; password = $operator.GetNetworkCredential().Password }
$token = Invoke-RestMethod "$base/csrf" -WebSession $operatorSession
$receiptHeaders = @{ 'Idempotency-Key' = [Guid]::NewGuid().ToString('N') }
$receiptHeaders[$token.headerName] = $token.token
$incomingId = 201
Invoke-RestMethod -Uri "http://127.0.0.1:8080/api/v1/incoming-stocks/$incomingId/receive" `
    -WebSession $operatorSession -Headers $receiptHeaders -ContentType 'application/json' `
    -Method Post -Body '{"receivedQuantity":30}'
```

예정 50개, 활성 예약 20개, 실제 검수 30개인 경우의 HTTP 200 응답 예시다.

```json
{"incomingStockId":201,"status":"RECEIVED","expectedQuantity":50,"receivedQuantity":30,"transferredQuantity":20,"inventoryId":12}
```

실물 수량은 30개, 실물 예약량은 20개 증가하고 새로 가용해지는 수량은 10개다. 입고 건의 예약량은 0이 된다. 기존 예약 ID·상태·우선권·생성 시각·배송 연결과 주문·용량은 유지한다. 예약이 없으면 검수량 0도 허용한다.

응답 유실 시 같은 운영자와 키, 같은 대상과 수량으로 재요청하면 최초 결과를 돌려준다. 같은 키에 다른 요청은 409이며 키 기록을 삭제한 뒤에도 RECEIVED 상태가 재입고를 막는다. 실물 또는 예정 예약량이 해당 활성 예약 합계와 다르거나 입고 후 실물 수량이 정수 상한을 넘으면 409 `INVALID_STATE`로 거부한다. [정상 입고의 잠금 범위와 롤백](../design/api-transaction-design.md#44-정상부족-입고-분기-t-05)에 근거를 정리했다.

### 부족 입고와 재할당

같은 입고 API에서 실제 수량이 활성 예약량보다 적어도 HTTP 200으로 입고를 완료한다. 예전 409 거부 정책을 대체했다. `transferredQuantity`는 이번에 실물로 옮긴 예약량이다. 이미 결제된 주문을 보호하기 위해 **부족 입고에 한해 CONFIRMED를 HELD보다 먼저 배분**한다. 같은 상태에서는 기존 우선 시각과 예약 ID 오름차순을 적용한다. 이미 만료된 주문은 먼저 정리한다.

- 한 예약의 일부만 확보하면 원본을 SUPERSEDED 이력으로 남기고 확보분과 SHORTFALL을 분리한다. 부족한 확정 수량만큼 미사용 출고 용량을 반환한다. 결제 상태와 남아 있는 배송 연결, 주문 만료 시각과 배송 기한은 유지한다.
- SHORTFALL은 실물 예약량에 포함되지 않는다. 원센터 동일 상품에서만 유효 부족분을 실시간으로 차감해 신규 주문과 결제 재배정으로부터 보호한다. 복구 대상 자신과 후순위의 보호량까지 다시 빼지 않는다.
- 입고와 복구 작업 등록은 함께 커밋한다. 이후 부족 예약 한 건의 전량을 확보할 수 있을 때만 별도 거래에서 복구한다. 여러 센터를 조합할 수 있다. 미결제는 HELD로, 결제 완료는 출고 용량과 배송을 확보해 CONFIRMED로 복구한다. 납기가 지난 결제 건은 권리를 남기고 FAILED로 표시해 담당자 확인이 필요하다.

[작업 설정](../../src/main/resources/application.yml)의 `warehouse.reallocation`은 기본 활성화 상태다. 실행 완료 5초 후 최대 50건을 다시 조회한다. 재고·용량 대기는 기본 60초, 일시적 오류는 10초부터 2배씩 ±20% 변동을 주며 지연 상한 300초, 최대 6회 시도다. [거래 경계와 잠금 순서](../design/api-transaction-design.md#입고-거래-a와-작업별-복구-거래-b) 및 [보호량 계산 근거](../design/allocation-recovery-test-plan.md#1214-지연부족고객-응답)를 참고한다.

### 임시 예약 만료

주문 생성은 서버 Clock으로 잠금 대기 전에 기록한 생성 시각에서 정확히 600초 후의 만료 시각을 저장한다. 대기로 만료 시각을 미루지 않으며 미커밋 시도가 만료에 도달하면 전체 롤백한다. 만료 처리와 결제 유효기간 판정은 PostgreSQL DB 시각을 사용한다.

| Spring 설정 키 | 초기값 | 의미 |
| --- | ---: | --- |
| `warehouse.expiration.enabled` | true | 시작 시 자동 스케줄 활성화 |
| `warehouse.expiration.fixed-delay-ms` | 10000 | 실행 완료 후 다음 실행까지의 밀리초 |
| `warehouse.expiration.batch-size` | 100 | 페이지당 조회할 주문 ID 수(1~100) |

`OrderExpirationScheduler.runOnce()` → `OrderExpirationRepository.findDue()` → 각 주문의 `OrderExpirationTransaction.expire()`에서 독립 트랜잭션 실행 → `ReservationService.expireHeldForOrder()` → 주문 EXPIRED 전이 → 커밋의 순서다. 후보 조회는 PENDING과 DB 시각 이하의 만료 시각에 기존 인덱스와 정렬 키 (expires_at, id)를 사용한다. 주문 잠금은 FOR UPDATE SKIP LOCKED이며 성공 직후 별도 clock_timestamp() 조회로 상태와 시각을 재검증한다. 주문 상품·입고 건·실물 재고·예약을 종류별 ID순으로 잠그고 HELD에서 실제 EXPIRED로 전이한 수량만 재고 예약량에서 차감한다. 실물 수량, 출고 용량, 주문 기록과 최초 멱등 응답은 그대로 보존한다.

한 페이지는 최대 100개의 ID 조회이며, 한 스케줄 실행은 최대 5페이지(기본 설정으로 최대 500개 ID)다. 가득 찬 페이지 뒤에는 즉시 다음 페이지를 조회한다. 5페이지를 채우면 마지막 키를 다음 실행에 전달한다. 빈 페이지 또는 한도보다 적은 페이지에서는 커서를 초기화하고 현재 실행을 종료한다. 잠기거나 실패한 주문은 해당 실행에서 건너뛰며 새 순회에서 다시 발견할 수 있다. 프로세스 재시작 시 메모리 커서는 초기화되고 DB의 PENDING 주문을 다시 조회한다. 5페이지와 10초는 추후 측정으로 조정할 초기값이다. 10초의 정리 지연은 결제 유효기간을 연장하지 않는다.

실제 개발 DB를 변경하지 않고 재현하려면 Docker 엔진을 기동하고 다음 테스트를 실행한다. 테스트는 DB 시각에 상대적인 데이터를 별도 PostgreSQL 18.7 컨테이너에서 생성한다. 자동 실행 테스트에서만 스케줄을 활성화해 긴 대기 없이 검증한다.

```powershell
.\gradlew.bat test --tests com.warehouse.OrderExpirationIntegrationTests --tests com.warehouse.AutomaticExpirationTests --tests com.warehouse.order.OrderExpirationTransactionTests
```

### 개발용 초기 데이터

| 데이터 | 생성 수 |
| --- | ---: |
| 고객 / 배송지 | 100 / 100 |
| 운영자 계정 | 1 |
| 상품 | 100 |
| 센터 / 배송 권역 | 5 / 15 |
| 실물 재고 | 500 |
| 입고 예정 재고 | 100 |
| 날짜별 출고 용량 | 70 (센터별 14일) |

합성 지역 코드와 가상 거리·소요 시간을 사용한다. 난수 시드는 20261216이며 지역별 기본 센터 2곳과 대체 센터 1곳을 등록한다. 최초 적재 시각을 기준으로 6~72시간 이후 입고 일정과 한국 시간 기준 오늘부터 14일간 출고 용량을 생성한다. 재기동 시 데이터나 날짜를 덮어쓰지 않는다. 시간이 지난 시나리오는 별도의 빈 개발 DB에서 재현한다. 실제 지역·도로망·인구 자료 검증은 후속 작업이다.

[로컬 전용 시드 마이그레이션](../../src/main/resources/db/local/V1.1__local_seed.sql)과 [로컬 설정](../../src/main/resources/application-local.yml)을 참조한다.
