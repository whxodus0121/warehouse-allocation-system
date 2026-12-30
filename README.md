# 다중 물류센터 주문·재고 할당 시스템

여러 물류센터에 분산된 재고를 주문에 배정한다. 배송 기한과 기존 구매 우선권을 지키면서 출고 건수, 배송 거리, 재고 편중과 센터별 출고 부하를 줄이는 것이 목표다.

**현재 상태 · 주문·예약·만료·모의 결제·입고·재할당·미출고 취소·분할 출고·배송 완료 구현**

핵심 13개 테이블과 재할당 작업 테이블, 저장소, 개발 데이터, 서버 메모리 세션 인증 기반, 주문 생성과 실물·입고 예정 재고의 임시 예약을 구현했다. 부분 확보·전량 미확보, 멱등 응답 및 미결제 주문의 출처별 예약 반환을 지원한다. 모의 결제에서 출고 용량을 확보하고 필요한 수량만 재할당한 뒤 배송을 준비한다.

## 주문 생성 API에서 확인한 병목

[1차 HTTP 부하 실험](docs/benchmarks/order-api-load/README.md)에서 주문마다 BCrypt 검증이 반복됐다. [2차 진단](docs/benchmarks/order-api-load/diagnosis/README.md)에서 실제 인증과 목표 125 RPS를 유지하며 풀을 10개에서 20개로 늘렸지만 완료 처리량은 112.6 → 110.2건/초였다. 풀 설정은 유지했다.

[인증 비교](docs/benchmarks/order-api-load/session-auth/README.md)에서는 서버 메모리 세션으로 로그인 결과를 재사용했다. 목표 125 RPS에서 주문 P95는 **1,094.55 → 27.88ms**, 측정 구간 내 완료는 86.1 → 124.9건/초였다. Basic은 8,076건 전부에서 BCrypt를 호출했다. 로그인 완료 후 세션 주문 11,253건에서는 호출이 없었고 고객 존재 여부는 계속 조회했다. 로그인 집중 시 비용이 남고 서버 재시작 시 세션을 잃는다.

2차 진단에서 동시 주문 쌍 554,766개가 후보 재고를 공유했지만 실제 예약 행은 한 쌍도 겹치지 않았다. [잠금 전략 비교](docs/benchmarks/order-api-load/selective-locking/README.md)에서는 같은 세션 인증과 풀 10개로 전체 후보 잠금 A, 선택 잠금 1회 실패 후 전체로 전환하는 B, 2회 실패 후 전환하는 C를 측정했다.

| 목표 250 RPS · 전량 확보 건/초 | A | B | C |
|---|---:|---:|---:|
| 후보 공유·예약 분리 | 67.0 | 158.1 | 158.0 |
| 동일 인기 상품 | 77.5 | 66.9 | 64.9 |
| 복수 상품 | 139.0 | 96.1 | 94.2 |
| 실물·입고 예정 혼합 | 176.3 | 107.4 | 107.9 |

후보만 겹칠 때 B는 요청당 잠금 행을 5개에서 1개로 줄여 최대 약 136% 개선됐다. 동일 행에 몰리면 경합이 남고, 소진 경쟁에서 B와 C는 각각 4,028회와 4,262회 재시도했다. 재검증 시 더 나은 센터를 놓칠 수도 있어 **기본 전략은 A로 유지**하고 B·C는 실험 소스에만 둔다.

인증 비교와 잠금 비교는 각각 30초씩 3회 측정한 중앙값이다. 같은 호스트에서 서버·DB·k6가 경쟁했고 발행 누락이 있었다. 잠금 SQL 시간에는 실행과 통신이 포함되며 순수 대기 시간은 측정하지 않았다.

## 로컬 실행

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

[세션 인증과 주문 API 재측정](docs/benchmarks/order-api-load/session-auth/README.md)에서 Basic 기준선, 로그인 포함 여부와 단일 서버 제약을 비교한다.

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

카운터와 일부 JVM 지표는 첫 이벤트 후 나타난다. JVM을 재시작하면 메모리 카운터가 초기화된다. [집계 방식과 한계](docs/design/api-transaction-design.md)를 참고한다.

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

응답 유실 시 같은 운영자와 키, 같은 대상과 수량으로 재요청하면 최초 결과를 돌려준다. 같은 키에 다른 요청은 409이며 키 기록을 삭제한 뒤에도 RECEIVED 상태가 재입고를 막는다. 실물 또는 예정 예약량이 해당 활성 예약 합계와 다르거나 입고 후 실물 수량이 정수 상한을 넘으면 409 `INVALID_STATE`로 거부한다. [정상 입고의 잠금 범위와 롤백](docs/design/api-transaction-design.md#44-정상부족-입고-분기-t-05)에 근거를 정리했다.

### 부족 입고와 재할당

같은 입고 API에서 실제 수량이 활성 예약량보다 적어도 HTTP 200으로 입고를 완료한다. 예전 409 거부 정책을 대체했다. `transferredQuantity`는 이번에 실물로 옮긴 예약량이다. 이미 결제된 주문을 보호하기 위해 **부족 입고에 한해 CONFIRMED를 HELD보다 먼저 배분**한다. 같은 상태에서는 기존 우선 시각과 예약 ID 오름차순을 적용한다. 이미 만료된 주문은 먼저 정리한다.

- 한 예약의 일부만 확보하면 원본을 SUPERSEDED 이력으로 남기고 확보분과 SHORTFALL을 분리한다. 부족한 확정 수량만큼 미사용 출고 용량을 반환한다. 결제 상태와 남아 있는 배송 연결, 주문 만료 시각과 배송 기한은 유지한다.
- SHORTFALL은 실물 예약량에 포함되지 않는다. 원센터 동일 상품에서만 유효 부족분을 실시간으로 차감해 신규 주문과 결제 재배정으로부터 보호한다. 복구 대상 자신과 후순위의 보호량까지 다시 빼지 않는다.
- 입고와 복구 작업 등록은 함께 커밋한다. 이후 부족 예약 한 건의 전량을 확보할 수 있을 때만 별도 거래에서 복구한다. 여러 센터를 조합할 수 있다. 미결제는 HELD로, 결제 완료는 출고 용량과 배송을 확보해 CONFIRMED로 복구한다. 납기가 지난 결제 건은 권리를 남기고 FAILED로 표시해 담당자 확인이 필요하다.

[작업 설정](src/main/resources/application.yml)의 `warehouse.reallocation`은 기본 활성화 상태다. 실행 완료 5초 후 최대 50건을 다시 조회한다. 재고·용량 대기는 기본 60초, 일시적 오류는 10초부터 2배씩 ±20% 변동을 주며 지연 상한 300초, 최대 6회 시도다. [거래 경계와 잠금 순서](docs/design/api-transaction-design.md#입고-거래-a와-작업별-복구-거래-b) 및 [보호량 계산 근거](docs/design/allocation-recovery-test-plan.md#1214-지연부족고객-응답)를 참고한다.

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

[로컬 전용 시드 마이그레이션](src/main/resources/db/local/V1.1__local_seed.sql)과 [로컬 설정](src/main/resources/application-local.yml)을 참조한다.

## 데이터 접근과 검증

- [Flyway V1](src/main/resources/db/migration/V1__create_core_schema.sql)이 제약조건과 인덱스를 포함한 스키마를 생성한다. [V2](src/main/resources/db/migration/V2__reallocation_jobs.sql)는 reallocation_jobs와 보호량 조회 함수, 인덱스를 추가한다. [V3](src/main/resources/db/migration/V3__protect_shipping_shortfalls.sql)는 SHIPPING 주문의 부족분 보호를 유지한다. [V4](src/main/resources/db/migration/V4__avoid_repeated_shortfall_scans.sql)는 부족분 보호 정책을 유지하고 자기 예약 조회를 비상관 서브쿼리로 분리한다. 기존 마이그레이션과 개발용 시드는 그대로 둔다. Hibernate는 `ddl-auto=validate`로 JPA 매핑과 실제 스키마의 불일치를 기동 시 검사한다.
- 신규 주문과 예약은 JPA로 관리한다. 주문 상품은 주문과 함께 저장한다. 만료 경로는 조건부 상태 전이·RETURNING 검증에 JDBC를 사용하며 같은 거래에서 JPA 관리 객체를 읽거나 수정하지 않는다. 실물·예정 재고와 출고 용량은 JDBC로만 읽고 변경해 JPA 캐시와 DB 값이 어긋날 위험을 줄인다.
- JDBC 조건부 `UPDATE`는 잔여량 검사와 수량 증가를 한 문장으로 처리한다. 별도 조회 후 갱신하는 사이에 값이 바뀌는 문제를 줄이며, 변경 행 수가 0이면 확보되지 않은 것으로 판단할 수 있다.
- Docker 엔진을 실행한 상태에서 `.\gradlew.bat clean build`로 검증한다. Testcontainers에서 PostgreSQL 18.7을 실행한다. 기본 프로필 테스트는 `warehouse_test`를, 로컬 프로필 테스트는 별도 컨테이너의 `warehouse_dev`를, 만료 테스트는 `warehouse_expiration_test`를 사용해 실제 개발 데이터와 분리한다. 테스트에는 Compose DB와 개발 비밀번호가 필요 없다.

### 빌드와 CI

[GitHub Actions](.github/workflows/ci.yml)는 main push, main 대상 PR 및 수동 실행에서 Ubuntu 24.04, Temurin 21, Gradle Wrapper와 Gradle 캐시를 사용한다. Docker 엔진과 Wrapper 실행 권한을 확인하고 아래 범위를 검증한다. Windows PowerShell 재현 명령은 다음과 같다.

```powershell
.\gradlew.bat build compileBenchmarkJava lockTrialTest faultTest --rerun-tasks --max-workers=1 --no-daemon
```

Linux에서는 `./gradlew`로 실행하며 CI 시간대는 Asia/Seoul로 설정한다. 자식 JVM은 현재 Java 설치 경로에서 실행하고 테스트별 임시 DB와 자격 증명을 사용한다. 테스트 실패 시 Actions 실행 페이지의 `test-reports`에서 HTML 및 XML을 7일간 확인할 수 있다. CI는 30분으로 제한한다. 부하 발생과 장시간 성능 비교는 공유 러너의 자원 편차와 반복 실행 비용 때문에 제외하고 벤치마크 코드만 컴파일한다.

### 검증 결과

PostgreSQL 18.7 Testcontainers를 사용한 로컬 검증에서 일반 테스트 **234건**, 선택적 잠금 **10건**, [실제 장애 복구](docs/design/fault-recovery.md) **5건**이 통과했다. 총 249건에서 실패·오류·건너뜀은 0건이다. 기존 243건에 모니터링 테스트 6건을 추가했다.

| 테스트 | 건수 | 확인한 내용 |
| --- | ---: | --- |
| [스키마와 트랜잭션](src/test/java/com/warehouse/SchemaIntegrationTests.java) | 2 | 기본 프로필에서 V1~V4 적용, 14개 테이블, 재실행 시 추가 적용 0건, JPA와 JDBC의 동시 롤백 |
| [예정 재고 할당](src/test/java/com/warehouse/IncomingAllocationTests.java) | 6 | 혼합 예약, 출처 변경, 기한 재검증, 결제·만료와 집계 불일치 |
| [입고 시각](src/test/java/com/warehouse/IncomingScheduleTests.java) | 2 | 검수·준비·배송 마감 경계와 날짜별 중복 방지 |
| [정상·부족 입고](src/test/java/com/warehouse/ReceiptIntegrationTests.java) | 24 | 실제 운영자 HTTP, 결제 우선 배분·예약 분리·용량 반환, 장애 복구 |
| [입고 경쟁](src/test/java/com/warehouse/IncomingConcurrencyTests.java) | 22 | 동시 예약, 중복 입고, 입고 분기 재시도·신규 주문·결제·만료·작업자 경합 |
| [재할당 복구](src/test/java/com/warehouse/ReallocationIntegrationTests.java) | 20 | V3 → V4 결과 보존·원센터 보호·복구 순위·복수 센터·납기·오류와 재발견 |
| [자동 재할당](src/test/java/com/warehouse/AutomaticReallocationTests.java) | 1 | 만료 스케줄러가 꺼진 상태에서 실제 주기 실행 |
| [데이터 접근](src/test/java/com/warehouse/DatabaseIntegrationTests.java) | 14 | 주문 저장·재조회, 재고·용량 조건부 변경, 중복·수량·외래키·예약 출처 등 제약조건 |
| [HTTP 상태 확인](src/test/java/com/warehouse/WarehouseApplicationTests.java) | 2 | 실제 서버 HTTP 200 및 UP, 로컬 프로필 외 인증 확인 경로 차단 |
| [업무 지표](src/test/java/com/warehouse/BusinessMetricsTests.java) | 2 | 재시도 한도 소진 및 계측 실패 격리 |
| [개발 기반](src/test/java/com/warehouse/LocalFoundationTests.java) | 14 | 초기 데이터·권역·날짜, 재마이그레이션, V1.1 → V2 → V3 → V4 업그레이드와 기존 데이터 보호, 계정 매핑·해시, 실제 HTTP 인증·역할·CSRF |
| [기본 할당 계산](src/test/java/com/warehouse/AllocationServiceTests.java) | 14 | 20km 동점, 권역 우선, 출고 마감, 날짜 간 재고 중복 방지, 상품 순위, 비용·기한 비교 |
| [모의 결제 통합](src/test/java/com/warehouse/PaymentIntegrationTests.java) | 28 | 재할당, 분할, 용량, 멱등성, 실패 원복과 재시도 |
| [결제 시각과 자동 만료](src/test/java/com/warehouse/PaymentTimingTests.java) | 4 | 실제 잠금 대기와 만료 선점 양방향 경쟁 |
| [결제 경계](src/test/java/com/warehouse/order/PaymentBoundaryTests.java) | 1 | 고정 시각으로 만료 직전·동일·직후 비교 |
| [출고 계획](src/test/java/com/warehouse/PaymentPlannerTests.java) | 7 | 준비 시간과 납기, 합배송과 분할 비용, 재고·용량 공유 |
| [주문·결제·취소·배송 HTTP 및 주문 경쟁](src/test/java/com/warehouse/OrderIntegrationTests.java) | 26 | 주문·실물 예약, HTTP 권한 및 입력, 멱등 응답, 경쟁·롤백, 배송 옵션 비교, 실제 잠금 후 기한 선택과 만료 후 재전송 |
| [취소와 배송](src/test/java/com/warehouse/FulfillmentIntegrationTests.java) | 13 | 혼합 예약 취소, 분할 출고, 배송 완료 판정, SHIPPING 중 부족 입고와 복구 |
| [취소와 배송 경합](src/test/java/com/warehouse/FulfillmentConcurrencyTests.java) | 15 | 출고일 불일치와 롤백, 잠금 대기 후 시각 확인, 익일 배송 완료, 중복 요청, 응답 저장 장애와 재시도 |
| [출고일 경계](src/test/java/com/warehouse/shipment/DispatchDateTests.java) | 1 | 서울 자정 직전과 정각, 다음 날 출고 거부 |
| [주문 재시도 정책](src/test/java/com/warehouse/order/OrderServiceTests.java) | 2 | 후보 ID 재조회, 원래 요청의 명시·생략 여부 유지, 거래 대역의 새 계획 비교 |
| [만료 통합](src/test/java/com/warehouse/OrderExpirationIntegrationTests.java) | 12 | 실물 반환, 상태·수량 검증, 독립 거래 경쟁, 페이지·커서·롤백·재처리 |
| [만료 경계](src/test/java/com/warehouse/order/OrderExpirationTransactionTests.java) | 1 | 판정 함수의 마감 직전·동일·직후 |
| [자동 만료](src/test/java/com/warehouse/AutomaticExpirationTests.java) | 1 | 실제 스케줄러 자동 실행 및 DB 상태 확인 |

별도 임시 Compose DB와 실행 JAR를 사용한 최초 기동·재기동에서도 인증 성공, 미인증 401, health UP, 시드 개수 유지, 변경한 재고 수량과 원래 입고 시각 보존을 확인했다.

이전 주문 생성 단계에서는 별도 임시 Compose DB와 실행 JAR를 사용해 실제 HTTP 주문과 동일 키 재전송을 확인했다. HTTP 201 및 Location, 주문 1건·키 1건·HELD 합계 2·재고 예약량 2·용량 차감 0을 확인했다.

#### 이전 할당 개선 회귀 검증

개선 전 `test --tests com.warehouse.AllocationServiceTests --tests com.warehouse.order.OrderServiceTests`에서 12건 중 8건의 실패를 확인했다. 기존 사과·바나나 예와 재고 비율, 중복 날짜, 0 재고, 큰 수량, 묶음 출고, 배송 기한 및 재시도 반례를 추가한 뒤 구현을 수정했다.

| 반례 | 개선 전 | 개선 후 |
| --- | --- | --- |
| 고양 사과 8·바나나 10, 당일 용량 10 / 인천 사과 15, 용량 20. 사과 10·바나나 5 요청 | 사과 10, 바나나 2 확보 | 사과 10, 바나나 5 확보. 고양 사과 5·바나나 5, 인천 사과 5 |
| 센터 수 동률·재고 비율 차이 | 상품 1에 4, 상품 2에 1 | 비율 높은 상품 2에 5 |
| 중복 날짜가 있는 후보 | 상품 1에 5, 상품 2에 2 | 상품 2에 5, 상품 1에 2. 센터와 재고 중복 집계 방지 |
| 0 재고 포함 | 5개 확보 | 10개 확보, 0 재고 상품은 미확보 |
| 정수 한계에 가까운 비율 | 낮은 ID 상품 3개 확보 | 비율 높은 상품 3개 확보 |
| 거리 15km, 실물 10, 당일 용량 4, 익일 용량 10 | 4+6 분할, 2회 출고, 50점 | 익일 10개 일괄, 1회 출고, 15점 |
| 미지정 기한, 당일 40점·익일 15점 전량 가능 | 당일 선택 | 익일 선택, 동점이면 당일 |
| 임시 실패 후 후보가 익일로 변경 | 기한이 익일로 변경됨 | 당시 계약에서 최초 당일 유지 (현재 미지정 기한의 잠금 후 재선택으로 변경) |
| 확장 중간 구현의 대체 가능 센터 및 기본 부분 계획 반례 | 전량·최선 확보량 단언 실패 | 대체 후보 활용 전량 10개, 더 나은 기본 부분 계획 11개 유지 |

이전 단계에서는 순수 계산 테스트에서 입력 순서 반전, 동일 비율의 상품 ID 동점, 날짜별 공유량 및 출고 마감을 확인했다. 실제 PostgreSQL HTTP 테스트에서는 고양·인천 전량 확보, 순서가 다른 요청의 동일 키 재전송, 명시 기한과 미지정 기한 비교, 잠금 대기 후 소진된 재고의 최초 기한 유지(201, 부족, 결제 불가), 용량 미차감을 확인했다. 재시도 기한 유지 테스트는 거래 호출을 대역으로 실행했으며 SQLSTATE 주입 테스트와 실제 PostgreSQL 잠금 대기도 별도로 수행했다.

#### 잠금 이후 자동 배송 기한과 만료 검증

이전 구현은 잠금 전에 자동 기한을 결정해 오늘 재고가 잠금 대기 중 소진되면 익일 전량 확보를 놓쳤다. 새 계약의 실제 HTTP 회귀 테스트를 개선 전 실행했을 때 2건 중 미지정 기한 1건이 실패했다. 개선 후에는 다음을 확인했다.

| 검증 | 결과 |
| --- | --- |
| 오늘 재고 소진 중 명시 기한 | 당일 유지, 부족 2개, HTTP 201, 결제 불가 |
| 같은 조건에서 미지정 | 익일 전량 2개 확보, HTTP 201, 결제 가능 |
| 잠금 중 서버 Clock 90초 진행 | 응답 만료는 최초 생성 시각 +600초 유지 |
| 자동 기한 재전송 및 실제 만료 후 재전송 | 최초 HTTP 201·본문·Location 유지, 주문·예약 추가 없음 |
| 재시도 기한 | 후보 재조회, 미지정만 새 시도에서 선택, 명시는 고정(거래 호출 대역 테스트) |
| 만료 직전·동일·직후 | PENDING의 동일·직후만 만료 가능(판정 함수 테스트) |
| 같은 재고의 다른 주문 | A 5개, B 10개일 때 A 만료 후 15→10, 재실행 후 10 |
| 정상·부분·0 확보 및 여러 상품·센터 | 실제 HELD만 반환, 주문 EXPIRED, 실물·용량 유지 |
| 동일 주문 만료 경쟁 | 독립 거래 두 건 중 한 건만 만료 |
| 잠금·확정 상태 경쟁 | 잠긴 주문 건너뜀, 확정 상태는 무변경(결제 대신 독립 DB 상태 전이 모사) |
| 105개 후보 | 100개와 5개 두 페이지, 105건 만료 |
| 페이지 크기 2, 최대 5페이지 | 첫 실행 조회 10·만료 8·건너뜀 1·실패 1, 다음 실행 조회 2·만료 2, 실패·잠금 지속 시 순회당 1회만 재시도, 장애 해소 뒤 2건 만료 |
| 수량 반환 실패 및 미지원 출처·전이 | 해당 주문 전체 롤백, 다른 주문 계속 처리 |
| 커서 재시작 모사 | 새 스케줄러 인스턴스가 건너뛴 주문까지 회수 |
| 자동 실행 | 200ms 테스트 주기의 실제 스케줄 실행으로 만료·재고 반환 |

실제 잠금 대기는 PostgreSQL의 pg_blocking_pids로 확인했다. 스케줄러 인스턴스 재생성은 프로세스 재기동 시 커서 소실을 모사한 결과이며 실제 프로세스 재시작과 실제 결제는 미검증이다. 만료 DB 시각은 고정 미래 시각의 주문 생성 테스트 Clock과 분리했다. 잠금 후 계획 계산으로 계산 중 재고 잠금 보유 시간이 늘 수 있으며 실제 처리량과 지연, 부분 인덱스 실행계획 및 정리 주기는 후속 측정 사항이다.

#### 주문 경쟁 검증

PostgreSQL 18.7 Testcontainers, Java 21.0.13.1, Gradle 8.14.9, Docker Desktop Linux 엔진 29.10.2(12 vCPU, 약 7.72 GiB 메모리), Windows Ryzen 5 5600(6코어 12스레드, 약 15.9 GiB RAM)에서 실행했다. 동시 요청은 독립 트랜잭션을 시작하는 공개 주문 서비스 호출로 실행했다. HTTP 인증과 CSRF는 별도 실제 HTTP 테스트로 검증했다.

| 시나리오 | 요청 | 결과 | 최종 확인 |
| --- | ---: | --- | --- |
| 재고 30개에 서로 다른 키로 1개씩 경쟁 | 100 | 전량 30, 전량 미확보 70, 시스템 실패 0 | 주문 100건, 실물 30, 예약량 30, HELD 합계 30 |
| 동일 키·동일 요청 동시 재전송 | 2 | 동일 201 응답 2건, 실패 0 | 주문 1건, 예약량 및 HELD 합계 2 |
| 두 상품의 입력 순서를 반대로 한 주문 경쟁 | 2 | 전량 1, 부분 1, 실패 0 | 상품별 실물 30, 예약량 및 HELD 합계 각각 30 |
| 두 번째 예약 INSERT 강제 실패 | 1 | HTTP 500, 전체 롤백 | 주문·키·두 재고의 예약량과 HELD 합계 모두 원복, 동일 키 재시도 성공 |
| SQLSTATE 40P01 주입 | 1 | 새 거래에서 재시도 성공 | 주문·키 각각 1건, 재고별 HELD 합계 일치 |

100개 경쟁 요청은 Java 가상 스레드와 시작 래치를 사용해 주문 정합성을 확인했다. 아래 단일 재고 벤치마크와 별개이며 주문 API의 처리량과 응답 시간은 측정하지 않았다. 이 표의 40P01은 DB 트리거로 주입했다. 별도 [장애 복구 실험](docs/design/fault-recovery.md)에서 실제 교착과 새 트랜잭션 재시도를 확인했다. 연속 교착에 따른 재시도 소진은 후속 과제다.

### 모의 결제 검증

초기 결제 구현은 비교할 계획과 교체할 예약을 줄이기 위해 대체 센터를 한 곳으로 제한했다. 이 조건 때문에 합계 10개를 보낼 수 있는 두 센터의 재고 6개와 4개가 모두 후보에서 제외됐다. 현재는 기존 예약을 가능한 만큼 유지한 뒤 부족분을 분할한다. 추가 출고의 포장·운송 부담을 반영해 출고 그룹이 하나 늘 때마다 20km 상당의 비용을 더한다.

개선 전 선별 테스트 34건에서 7건이 실패했고 변경 후 같은 34건이 모두 통과했다. 기존 단일 센터 강제 테스트의 비용 비교는 유지하고 두 센터 조합을 거부하던 단언을 수량별 성공 검증으로 변경했다.

| 사례 | 확인 결과 |
| --- | --- |
| 고양 출고 불가 / 10개 필요 | 변경 전 거부 → 인천 6개와 부천 4개, READY 2건 |
| 고양 3개 가능 / 10개 필요 | 변경 전 거부 → 고양 3개 유지, 인천 4개와 부천 3개, READY 3건 |
| 고양 10km와 인천 20km 출고 예정 | 인천 합배송 50점 선택, 부천 5km 추가 시 75점 |
| 총 9개만 가능 / 10개 필요 | 실제 HTTP 409, 원본 예약·우선권·기한 유지, 새 키와 배송 없음 |
| 같은 재고가 두 날짜에 존재 | 서로 다른 부족분이 8개를 요구해도 가용 7개까지만 사용 |
| 두 상품이 같은 용량을 사용 | 공유 한도 4개를 각 2개씩 사용하고 나머지 3개는 다른 센터에 배정 |
| 대체 재고 두 곳과 용량 확보 후 강제 실패 | 거래 전후 7개 테이블의 행 일치 |

후보마다 첫 출고 그룹을 달리하는 [제한된 탐색](docs/design/allocation-recovery-test-plan.md#1011-결제와-재할당)을 사용한다. 앞선 부족분의 결정을 되돌리지 않아 전량 확보가 가능한 조합이나 최저 비용을 놓칠 수 있다. 계산 중 잠금이 유지되므로 후보 수에 따른 지연과 경합은 추가 측정이 필요하다.

실제 HTTP로 주문 생성부터 결제 성공·재전송, 소유권·권한·CSRF와 요청 본문 거부를 확인했다. 아래 동시 요청은 독립 PostgreSQL 거래에서 서비스로 직접 호출했다.

| 경쟁 조건 | 결과 |
| --- | --- |
| 한 주문에 같은 키 2건 | 200 두 건, 모의 승인·배송·재할당 각 한 번, 용량 5개 확보 |
| 한 주문에 서로 다른 키 2건 | 200 한 건과 409 한 건, 배송 한 건, 용량 5개 확보 |
| 용량 5개에 서로 다른 주문이 4개씩 요청 | 200 한 건과 409 한 건, 최종 사용량 4개 |
| 두 주문이 인천 6개와 부천 4개를 각각 전량 요청 | 200 한 건과 409 한 건, 대체 센터별 예약량과 사용 용량 6개·4개, 미결제 주문 HELD 10개 유지 |
| 결제 선점 후 만료 도래 | 수동 만료 순회가 잠긴 주문을 건너뛰고 결제가 기한 후 커밋됨 |
| 자동 만료가 먼저 잠금 | 대기하던 결제는 409, 예약 재고 한 번만 반환 |

용량·재고·배송·주문 변경 직후 DB 트리거로 오류를 주입하고 모의 승인 거부도 별도로 검증했다. 실패 전후 7개 테이블의 행을 비교했다. 결제 중 40P01 주입 시 두 번째 시도에서 성공했다. 실제 PG, 순환 교착 및 부하 한계는 검증하지 않았다.

### 입고 검증 결과

이전 정상 입고 단계에서 실물 전용 테스트의 미지원 출처 사례는 상품이 다른 예정 예약을 거부하는 사례로 바꿨다. 예약 상태와 수량 불변 검증을 유지하고 정상 예정 예약의 처리는 별도 검증했다. 고정된 과거 예정 시각을 쓰던 저장소 테스트는 DB 현재 시각 기준 다음 날로 변경했다.

아래 경쟁은 격리된 PostgreSQL 18.7에서 서비스 메서드를 독립 트랜잭션으로 호출해 검증했다. 선후관계가 중요한 사례는 제어용 연결로 실물 또는 예약 행을 잠그고, `pg_blocking_pids()`와 대기 SQL로 두 업무의 실제 대기 순서를 확인한 후 잠금을 풀었다.

| 경쟁 조건 | 거래 종료 후 결과 |
| --- | --- |
| 예정 10개에 한 개씩 30개 주문 | 전량 10건, 부족 20건, 예정 예약량과 HELD 합계 각 10개 |
| 한 입고에 같은 키 두 요청 / 다른 키 두 요청 | 각각 200·200 / 200·409, 두 경우 모두 실물 10개만 증가 |
| 10개 입고와 4개 결제, 양쪽 선행 순서 | 실물 10개, 실물 예약 4개, 예정 예약 0개, READY 배송 연결 및 용량 4개 |
| 10개 입고와 4개 만료, 양쪽 선행 순서 | 실물 10개, 두 출처의 활성 예약 0개, 만료 재호출 무변경. EXPIRED 이력은 입고 선행 시 실물, 만료 선행 시 예정분에 남음 |
| 10개 입고와 12개 신규 주문 | 기존 실물 행이 있으면 10개 확보·2개 부족. 최초 입고로 실물 행이 생기고 기존 예약이 4개이면 신규 주문은 6개 확보·6개 부족 |
| 같은 센터·상품의 입고 두 건 | 기존 행 유무에 관계없이 실물 한 행에 10 + 7 = 17개. 미커밋 INSERT 대기를 강제한 경우에도 기존 예약 4개 보존 |

실물 증가 직후, 예약 출처 이전 중, 입고 완료 직전에 DB 트리거로 실패를 주입했다. SQL 오류 없이 예약 한 행의 이전만 누락시킨 경우에도 변경 건수 불일치로 전체 롤백됐다. 주문·품목·실물·입고·예약·배송·용량·멱등 기록 및 재할당 작업 9개 테이블의 행이 실패 전과 같았고 트리거와 함수를 제거한 뒤 같은 키로 재처리할 수 있었다. 운영자 인증과 CSRF, 입력 검증과 응답 재생은 실제 HTTP에서도 확인했다. 대량 입고의 메모리 사용량·잠금 시간·처리량과 실제 순환 교착은 검증하지 않았다.

### 부족 입고와 작업 복구 검증

기존 부족 입고 거절 테스트는 새 정책에 맞춰 20개 예약에 19개 입고 시 확정 12개·임시 7개 확보, 부족 1개 및 멱등 재전송 검증으로 교체했다. 100개 중 60개 입고 시 확정 30개씩 두 건이 우선 확보됐다. 검수량 0인 부족 입고와 재전송은 실제 운영자 HTTP로도 확인했다.

- 별도 PostgreSQL 거래에서 입고와 결제·만료·주문을 경합시켰다. 새 주문이 예상 수량을 바꾸면 정상·부족 예측 양쪽에서 새 거래로 재시도했다. 동일 작업에 두 작업자가 접근하거나 작업이 이미 잠긴 경우 중복 확보가 없었다.
- 보호 중인 실물 4개에 신규 주문 4개가 먼저 접근해도 신규 확보 0개, 복구 4개였다. 타센터에서 4개를 복구하는 중 원센터에 4개가 입고되면 원센터 예약은 0개였고 이후 신규 주문이 4개를 확보했다.
- 작업 등록과 입고 완료 단계의 강제 실패는 9개 테이블을 원복했다. 복구 완료 시 40P01을 주입했을 때 업무 8개 테이블은 원복되고 실패 기록만 남았다. 실패 기록도 쓸 수 없도록 트리거로 막은 경우 기존 PENDING을 다시 발견했다.
- 실제 자동 실행과 스케줄러 객체 재생성을 확인했다. 별도 `faultTest`에서 재할당 도중 자식 JVM을 강제 종료하고 같은 DB로 재기동해 미완료 작업의 단일 복구를 확인했다.

### 후속 구현 및 검증

- 주문 커밋 후 HTTP 응답 유실과 별개로 PostgreSQL COMMIT 응답 자체가 유실되는 상황과 DB 서버 장애를 검증한다.
- 보호량 집계와 저장 합계의 단일 연결 비교에 이어 혼합 부하에서 원센터 잠금 대기, 재할당 작업 큐의 초당 완료 건수와 완료 지연을 측정한다.
- 지연 일정 변경과 고객 동의, 복구 실패 및 납기 경과 건의 운영자 처리 흐름을 설계하고 검증한다.
- 실제 외부 결제 연동 전 승인 결과 저장, 보상 처리 및 장애 복구 기준을 정한다.
- 멱등 키 보존 기간 후 정리 작업과 운송 중단 요청의 상태 전이를 검증한다.

## 핵심 정책 (설계 기준)

- 최초 주문 생성 시각부터 임시 예약은 10분간 유효하다. 추가 확보, 재할당, 결제 실패로 만료 시각을 연장하지 않는다.
- 배송 기한과 출고 용량을 충족하는 후보를 대상으로 단일 센터 최선안과 그리디안을 비교한다. 묶음 처리 후 예상 출고가 한 건 늘어날 때 거리 20km에 해당하는 부담을 더한다.
- 결제 시 정상 배정은 유지한다. 기존 센터에서 처리하지 못한 수량만 기한 내 여러 적격 센터로 나눈다. 대체 계획 전체가 성공할 때 기존 배정을 교체한다.
- 입고 부족분의 우선권은 부족이 발생한 원래 센터의 동일 상품에서 새로 가용해진 재고에만 적용한다. 다른 센터의 미예약 재고는 일반 할당 조건으로 탐색한다.

## 기술과 선정 이유

| 기술 | 선정 이유 |
| --- | --- |
| Java 21 · Spring Boot 4.1.3 · Gradle Wrapper 8.14.9 | 실행·빌드 버전을 고정해 개발 환경과 CI에서 같은 기준으로 검증한다. |
| 모듈러 모놀리스 | 주문·재고·할당·출고의 책임을 구분하고, 핵심 상태 변경을 단일 애플리케이션과 DB 트랜잭션으로 처리한다. |
| PostgreSQL 18.7 · Flyway | 재고와 용량의 제약조건 및 동시 갱신을 DB에서 다루고, 같은 스키마 변경을 재현한다. |
| Spring Data JPA · Spring JDBC | 주문과 상태 저장에는 JPA를 사용하고, 재고와 용량에는 JDBC 조건부 갱신을 사용한다. 같은 트랜잭션에서 두 변경이 함께 롤백되는지 검증한다. |
| Spring Security · HttpSession | 로컬 계정의 인증 및 역할 경계를 구성하고 고객 ID를 인증 주체에서 해석한다. |
| Docker Compose · Testcontainers | 개발 DB를 유지하면서 테스트 실행 시 독립적인 실행 환경을 구성한다. |

## 재고 동시성 제어 방식 비교 실험

한 요청이 재고 한 행에서 1개를 예약할 때 요청 집중도와 품절 여부가 처리량에 미치는 영향을 비교했다. PostgreSQL 18.7 Testcontainers의 독립 테이블에서 JDBC, READ COMMITTED, 최대 50개 연결을 공통으로 사용했다. [예비 실험 10만 8천 건](docs/benchmarks/inventory-pilot/README.md)에 이어 [본 실험 110만 건과 CSV](docs/benchmarks/inventory-main/README.md)를 기록했다.

본 실험의 **재고 충분 90만 건**은 작업자 1·10·50명, 재고 1·100·10,000행에서 방식별로 5,000건씩 5회 측정했다. 아래는 방식별 225,000건의 합산 결과다. TPS는 롤백을 포함한 초당 거래 시도 수이고 Goodput은 초당 예약 성공 수다.

| 방식 | 성공률 | TPS | Goodput | 재시도 |
|---|---:|---:|---:|---:|
| A 조건부 UPDATE | 100% | 575.18 | 575.18 | 0 |
| B SELECT FOR UPDATE 후 일반 UPDATE | 100% | 522.67 | 522.67 | 0 |
| C 낙관적 락과 version 검증 | 89.50% | 875.91 | 479.77 | 142,666 |
| D SELECT FOR UPDATE 후 조건부 UPDATE | 100% | 521.01 | 521.01 | 0 |

- A는 9개 조건 중 7개에서 Goodput이 가장 높았다. C는 작업자 50명일 때 1행에 집중하면 5회 시도 한도에서 45.29%만 성공했고, 10,000행에 분산하면 100% 성공했다. 충돌로 재시도가 늘면 TPS가 높아도 성공 처리량은 낮을 수 있다.
- **재고 부족 20만 건**에서는 작업자 10·50명이 한 행의 100개를 두고 경쟁했다. 매회 정확히 100개가 예약됐다. 50명에서 A와 C의 100번째 성공 응답까지 걸린 시간 중앙값은 각각 380ms와 769ms였다. 이후 시작한 요청의 부족 응답은 각각 초당 10,623건과 11,916건이었다. 재고를 확보하는 속도와 품절 후 거절하는 속도는 구분해야 한다.

단일 수량 변경은 조건부 UPDATE 한 번으로 효율적으로 처리할 수 있다. 실제 주문은 여러 센터의 실물·입고 예정 재고, 날짜별 출고 용량과 부족 예약 보호량을 함께 고려한다. [주문 생성 거래](src/main/java/com/warehouse/order/OrderCreationTransaction.java)는 후보 재고를 잠근 뒤 최신 데이터를 다시 읽어 할당 계획을 계산한다. 계산 중 다른 거래가 잠근 재고를 변경하지 못하게 하고, [조건부 UPDATE](src/main/java/com/warehouse/inventory/InventoryRepository.java)로 최종 가용량을 검증한다.

계산 중에도 잠금을 보유하므로 대기가 길어질 수 있다. B보다 D의 합산 Goodput이 약 0.32% 낮았지만 통계적 유의성은 확인하지 않았다. 이 실험만으로 실제 다중 재고 처리 성능이나 현재 방식의 최적성을 판단할 수 없다. 주문 API 실험에서는 실제 차단 관계를 표본으로 관측했다.

Java 21과 Docker가 준비된 환경에서 아래 두 명령은 각각 예비 실험과 본 실험을 실행한다. 일반 빌드에는 포함되지 않는다.

```powershell
.\gradlew.bat inventoryBenchmark
.\gradlew.bat inventoryBenchmark -PbenchmarkProfile=main
```

## SHORTFALL 보호량과 PostgreSQL 실행 계획

예약 1만·10만·100만 건에서 일반 복합 인덱스와 부분 인덱스를 비교했다. 100만 건 균등 분포에서 후보 조회 중앙값은 일반 인덱스 구성 B의 3,405.67ms에서 업무 구성 C의 52.19ms로 줄었다. 인기 상품에 부족 권리가 몰린 경우에는 각각 143.38ms와 124.92ms였다. 저장 합계는 읽기가 빠르지만 만료·납기 경과와 복구 순위를 단일 수량으로 표현할 수 없어 원본 집계를 유지한다.

약 1초가 걸린 인기 상품 조회를 재현하면서 일반 계획에서 자기 예약 탐색이 2,500만 회의 필터 비교를 유발하는 경로를 확인했다. 최초 측정 당시 함수 내부 계획은 남아 있지 않다. V4는 자기 예약 조회를 비상관 서브쿼리로 분리한다. 업무 인덱스 C, 100만 건 집중 분포의 일반 계획에서 신규 보호량 조회 중앙값은 1,060.89 → 76.41ms, 중간 순위 복구는 1,150.03 → 80.24ms였다. 단일 연결 SQL 측정이며 전체 주문 처리량을 나타내지 않는다.

[인덱스·저장 합계 비교](docs/benchmarks/database-optimization/README.md) · [내부 계획 진단](docs/benchmarks/database-optimization/diagnosis/README.md) · [V3·V4 업무 함수 비교와 재현 방법](docs/benchmarks/database-optimization/protection-v4/README.md)

## 구현 순서와 검증 계획

1. 주문 생성, 실물·예정 예약, 정상 입고, 멱등 처리, 만료 해제와 중복 해제 방지를 구현했다. 모의 결제와 용량 확보, 제한적 재할당 및 READY 배송 생성까지 구현했다. 부족 입고 배분과 재할당 작업 복구를 추가했다.
2. 미출고 수량의 전체·부분 취소, 실제 출고와 배송 완료를 연결하고 분할 배송 중 부족분 복구와 주문 상태 전이를 검증했다.
3. 입고 지연·고객 간 교환, 부분 반품·보충을 순차적으로 검토한다. 핵심 13개 테이블과 재할당 작업 테이블을 사용하며 품목별 반품 기록은 후속 설계다.
4. JUnit Jupiter와 PostgreSQL Testcontainers로 상태 전이·락·롤백을 검증한 뒤, 동일 입력에서 거리 우선·출고 건수 우선·종합 평가를 비교한다. k6로 처리량·응답 시간·오류율을 측정할 계획이다.

기본 그리디는 출고 가능한 센터 수가 적은 상품부터, 동률이면 잔여 요청량 대비 가용 재고가 빠듯한 상품부터, 이후 상품 ID 순으로 처리한다. 날짜별 분할 계획과 마지막 날 일괄 계획을 비교하며, 품목을 배정할 때마다 후보와 용량을 재평가한다. 비교 대상이 제한된 휴리스틱이므로 가능한 모든 전량 조합이나 전역 최적성을 보장하지 않는다.

10분과 20km는 설계 기준이다. 평가 계수와 부하 조건은 초기 실험 설정이며, 할당 결과의 전역 최적성은 검증하지 않았다.

## 설계 문서

- [초기 기획 및 비즈니스 정책](docs/warehouse-allocation-planning.md)
- [모듈 및 클래스 설계](docs/design/class-design.md)
- [DB 및 상태 전이 설계](docs/design/db-state-design.md)
- [API 및 트랜잭션 설계](docs/design/api-transaction-design.md)
- [할당 알고리즘, 장애 복구 및 구현·테스트 계획](docs/design/allocation-recovery-test-plan.md)

설계 문서 간 기준이 충돌하면 할당·복구·테스트 계획의 **3-8~3-10**을 적용한다.
