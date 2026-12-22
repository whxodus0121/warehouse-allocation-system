# 다중 물류센터 주문·재고 할당 시스템

여러 물류센터에 분산된 재고를 주문에 배정한다. 배송 기한과 기존 구매 우선권을 지키면서 출고 건수, 배송 거리, 재고 편중과 센터별 출고 부하를 줄이는 것이 목표다.

**현재 상태 · DB·개발용 인증 기반 및 주문 생성·실물 임시 예약·만료 처리 구현 완료**

핵심 13개 테이블과 저장소, 개발 데이터, HTTP Basic 인증 기반, 주문 생성과 실물 재고 임시 예약을 구현했다. 부분 확보·전량 미확보, 멱등 응답 및 미결제 주문의 실물 예약 반환을 지원한다.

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
$credential = Get-Credential -UserName customer001 -Message "개발 고객 계정"
Invoke-RestMethod -Uri http://127.0.0.1:8080/api/v1/auth/me `
    -Authentication Basic -Credential $credential -AllowUnencryptedAuthentication
$csrf = Invoke-RestMethod -Uri http://127.0.0.1:8080/csrf `
    -Authentication Basic -Credential $credential -AllowUnencryptedAuthentication -SessionVariable authSession
```

인증 정보는 인증 객체에서 고객 ID로 해석한다. 주문 생성 요청에는 Basic 인증과 함께 위 세션(`-WebSession $authSession`) 및 `$csrf.headerName`에 해당하는 헤더의 토큰 값 `$csrf.token`을 전달한다. 고객은 주문·배송지 경로, 운영자는 입고·출고·검수·복구 경로에 접근할 수 있다. 주문 생성 API에서 배송지 소유권을 확인한다. 다른 업무 API의 소유권 확인은 후속 구현이다.

HTTP Basic과 공유 개발 비밀번호는 로컬 테스트 전용이다. `local` 프로필은 기본적으로 루프백 주소에서 실행된다. 기본 프로필에서는 개발 계정과 인증 확인 API가 비활성화되고 health 외 보호 경로는 차단된다. 운영 DB와 개발 DB를 분리한다.

### 주문 생성 요청

고객 계정으로 위에서 발급받은 CSRF 토큰과 세션을 사용한다. 새 개발 DB에서 `customer001`의 배송지 ID는 1이다.

```powershell
$key = [Guid]::NewGuid().ToString('N')
$headers = @{ 'Idempotency-Key' = $key }
$headers[$csrf.headerName] = $csrf.token
$body = @{ addressId = 1; items = @(@{ productId = 1; quantity = 2 }) } | ConvertTo-Json -Depth 4

$response = Invoke-WebRequest -Uri http://127.0.0.1:8080/api/v1/orders `
    -Authentication Basic -Credential $credential -AllowUnencryptedAuthentication `
    -WebSession $authSession -Headers $headers -ContentType 'application/json' `
    -Method Post -Body $body
$response.StatusCode
$response.Headers.Location
$response.Content
```

201 응답에는 주문 ID, PENDING 상태, 만료 시각, 배송 기한, 서버 계산 금액, 품목별 요청·확보·부족량, 결제 가능 참고값이 포함된다. 재전송할 때 동일한 `$headers`와 `$body`를 사용하면 최초 상태·본문·Location을 재사용한다. 같은 키에 다른 요청은 409다. 별도의 신규 주문에는 새 키를 생성한다.

배송 기한을 선택하려면 요청에 ISO 8601 오프셋 포함 `deliveryDeadline`을 전달한다. 예를 들어 한국 시간 기준 현재 또는 다음 업무일 20시의 미래 시각이다. 이 구현의 업무일은 달력 날짜이며 휴일은 구분하지 않는다. 생략하면 아직 지나지 않은 당일·익일 20시의 계획을 모두 비교한다. 총 확보 수량 내림차순, 완전 확보 품목 수 내림차순, 비용 점수 오름차순, 예상 출고 건수 오름차순, 거리 합 오름차순, 빠른 기한 순으로 선택한다. 비용은 거리 합 + 20 × max(0, 예상 출고 건수 - 1)이다. 고객이 명시한 기한과 커밋된 주문의 기한은 유지한다. 미지정 기한은 잠금 이후 최신 후보를 사용해 결정하며 롤백 후 새 시도에서는 다시 선택할 수 있다.

주문 생성과 실물 임시 예약 및 만료 해제를 제공한다. Location은 생성된 주문의 식별 경로이며 GET 조회 API는 후속 구현이다. 최초 생성 시각부터 10분이 도래한 PENDING 주문은 자동 만료 대상이다. 임시 출고 용량은 계획에만 반영하며 결제에서 다시 검증할 예정이다.

후속 결제 단계에서는 주문 잠금을 획득한 뒤 서버가 결제 요청을 처리하는 기준 시각부터 피킹·포장 30분을 계산하고 출고 마감·도로 소요 시간·기존 배송 기한 및 용량을 재검증한다. 주문 계산에서는 결제 대기 10분을 일괄 가산하지 않는다. 예를 들어 17시 30분 주문을 17시 39분에 결제 처리하면 18시 9분 준비 완료이므로 18시 당일 출고 마감을 넘어 당일 출고 확정이 불가능하다. 결제 API는 후속 구현이다.

주문 호출은 OrderController → OrderService(검증·후보 ID 수집·해시·재시도) → OrderCreationTransaction(멱등 선점·소유권/상품 재검증·재고 잠금·최신 후보 조회) → AllocationService.choose() → 신규 주문 및 HELD 예약 저장 → 멱등 응답 저장 → 커밋 순서다. 기존 Key 응답은 쓰기 거래의 선점 단계에서 바로 재사용한다.

### 임시 예약 만료

주문 생성은 서버 Clock으로 잠금 대기 전에 기록한 생성 시각에서 정확히 600초 후의 만료 시각을 저장한다. 대기로 만료 시각을 미루지 않으며 미커밋 시도가 만료에 도달하면 전체 롤백한다. 만료 처리와 후속 결제 유효기간 판정은 PostgreSQL DB 시각을 사용한다.

| Spring 설정 키 | 초기값 | 의미 |
| --- | ---: | --- |
| `warehouse.expiration.enabled` | true | 시작 시 자동 스케줄 활성화 |
| `warehouse.expiration.fixed-delay-ms` | 10000 | 실행 완료 후 다음 실행까지의 밀리초 |
| `warehouse.expiration.batch-size` | 100 | 페이지당 조회할 주문 ID 수(1~100) |

`OrderExpirationScheduler.runOnce()` → `OrderExpirationRepository.findDue()` → 각 주문의 `OrderExpirationTransaction.expire()`에서 독립 트랜잭션 실행 → `ReservationService.expireHeldForOrder()` → 주문 EXPIRED 전이 → 커밋의 순서다. 후보 조회는 PENDING과 DB 시각 이하의 만료 시각에 기존 인덱스와 정렬 키 (expires_at, id)를 사용한다. 주문 잠금은 FOR UPDATE SKIP LOCKED이며 성공 직후 별도 clock_timestamp() 조회로 상태와 시각을 재검증한다. 주문 상품·실물 재고·예약을 ID순으로 잠그고 HELD에서 실제 EXPIRED로 전이한 수량만 재고 예약량에서 차감한다. 실물 수량, 출고 용량, 주문 기록과 최초 멱등 응답은 그대로 보존한다.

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

- [Flyway V1](src/main/resources/db/migration/V1__create_core_schema.sql)이 제약조건과 인덱스를 포함한 스키마를 생성한다. Hibernate는 `ddl-auto=validate`로 JPA 매핑과 실제 스키마의 불일치를 기동 시 검사한다.
- 신규 주문과 예약은 JPA로 관리한다. 주문 상품은 주문과 함께 저장한다. 만료 경로는 조건부 상태 전이·RETURNING 검증에 JDBC를 사용하며 같은 거래에서 JPA 관리 객체를 읽거나 수정하지 않는다. 실물·예정 재고와 출고 용량은 JDBC로만 읽고 변경해 JPA 캐시와 DB 값이 어긋날 위험을 줄인다.
- JDBC 조건부 `UPDATE`는 잔여량 검사와 수량 증가를 한 문장으로 처리한다. 별도 조회 후 갱신하는 사이에 값이 바뀌는 문제를 줄이며, 변경 행 수가 0이면 확보되지 않은 것으로 판단할 수 있다.
- Docker 엔진을 실행한 상태에서 `.\gradlew.bat clean build`로 검증한다. Testcontainers에서 PostgreSQL 18.7을 실행한다. 기본 프로필 테스트는 `warehouse_test`를, 로컬 프로필 테스트는 별도 컨테이너의 `warehouse_dev`를, 만료 테스트는 `warehouse_expiration_test`를 사용해 실제 개발 데이터와 분리한다. 테스트에는 Compose DB와 개발 비밀번호가 필요 없다.

### 검증 결과

이전 주문 생성·할당 개선 단계의 빌드는 58건 통과였다. 이번 잠금 이후 할당·만료 처리 단계의 최종 빌드에서는 75건 통과, 실패·오류·건너뜀 각 0건을 확인했다. 기존 검증을 유지하고 변경된 기한 정책 테스트 및 만료 테스트를 추가했다.

| 테스트 | 건수 | 확인한 내용 |
| --- | ---: | --- |
| [스키마와 트랜잭션](src/test/java/com/warehouse/SchemaIntegrationTests.java) | 2 | 기본 프로필에서 V1만 적용, 핵심 13개 테이블, 재실행 시 추가 적용 0건, JPA와 JDBC의 동시 롤백 |
| [데이터 접근](src/test/java/com/warehouse/DatabaseIntegrationTests.java) | 14 | 주문 저장·재조회, 재고·용량 조건부 변경, 중복·수량·외래키·예약 출처 등 제약조건 |
| [HTTP 상태 확인](src/test/java/com/warehouse/WarehouseApplicationTests.java) | 2 | 실제 서버 HTTP 200 및 UP, 로컬 프로필 외 인증 확인 경로 차단 |
| [개발 기반](src/test/java/com/warehouse/LocalFoundationTests.java) | 8 | 초기 데이터·권역·날짜, 재마이그레이션, 기존 데이터 보호, 계정 매핑·해시, 실제 HTTP 인증·역할·CSRF |
| [기본 할당 계산](src/test/java/com/warehouse/AllocationServiceTests.java) | 14 | 20km 동점, 권역 우선, 출고 마감, 날짜 간 재고 중복 방지, 상품 순위, 비용·기한 비교 |
| [주문 생성 통합](src/test/java/com/warehouse/OrderIntegrationTests.java) | 19 | 주문·실물 예약, HTTP 권한 및 입력, 멱등 응답, 경쟁·롤백, 배송 옵션 비교, 실제 잠금 후 기한 선택과 만료 후 재전송 |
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

100개 경쟁 요청은 Java 가상 스레드와 시작 래치를 사용했다. 이 결과는 정합성 확인이며 처리량 또는 응답 시간 벤치마크는 수행하지 않았다. 40P01은 DB 트리거에서 주입해 검증했으며 실제 잠금 순환 교착 및 재시도 소진은 후속 검증 대상이다.

### 후속 구현 및 검증

- 예정 재고 확보 시 입고 예정 시각이 지났는지, 준비·배송 시간을 포함해 납기를 지킬 수 있는지 재검증한다. 현재는 입고 상태와 예정 시각 존재 여부, 잔여량만 검사한다.
- 주문·예약·재고·출고 용량 변경 중 일부가 실패하면 전체가 롤백되는지 검증한다.
- 멱등 키 보존 기간 후 정리 작업, 결제 등 후속 업무의 동일 키 요청 및 상태 전이를 검증한다.
- 서로 다른 업무 간 경쟁, 실제 교착 발생 및 재시도 소진, 대량 부하에서의 정합성과 지연을 검증한다.

## 핵심 정책 (설계 기준)

- 최초 주문 생성 시각부터 임시 예약은 10분간 유효하다. 추가 확보, 재할당, 결제 실패로 만료 시각을 연장하지 않는다.
- 배송 기한과 출고 용량을 충족하는 후보를 대상으로 단일 센터 최선안과 그리디안을 비교한다. 묶음 처리 후 예상 출고가 한 건 늘어날 때 거리 20km에 해당하는 부담을 더한다.
- 결제 시 정상 배정은 유지한다. 실패한 품목의 배정분에 한해 기존 센터의 배정을 재검사하고, 대체 센터는 최신 후보 중 한 곳까지만 평가한다. 대체 계획 전체가 성공할 때 기존 배정을 교체한다.
- 입고 부족분의 우선권은 부족이 발생한 원래 센터의 동일 상품에서 새로 가용해진 재고에만 적용한다. 다른 센터의 미예약 재고는 일반 할당 조건으로 탐색한다.

## 기술과 선정 이유

| 기술 | 선정 이유 |
| --- | --- |
| Java 21 · Spring Boot 4.1.3 · Gradle Wrapper 8.14.9 | 실행·빌드 버전을 고정해 개발 환경과 CI에서 같은 기준으로 검증한다. |
| 모듈러 모놀리스 | 주문·재고·할당·출고의 책임을 구분하고, 핵심 상태 변경을 단일 애플리케이션과 DB 트랜잭션으로 처리한다. |
| PostgreSQL 18.7 · Flyway | 재고와 용량의 제약조건 및 동시 갱신을 DB에서 다루고, 같은 스키마 변경을 재현한다. |
| Spring Data JPA · Spring JDBC | 주문과 상태 저장에는 JPA를 사용하고, 재고와 용량에는 JDBC 조건부 갱신을 사용한다. 같은 트랜잭션에서 두 변경이 함께 롤백되는지 검증한다. |
| Spring Security · HTTP Basic | 로컬 계정의 인증 및 역할 경계를 구성하고 고객 ID를 인증 주체에서 해석한다. |
| Docker Compose · Testcontainers | 개발 DB를 유지하면서 테스트 실행 시 독립적인 실행 환경을 구성한다. |

## 구현 순서와 검증 계획

1. 주문 생성, 실물 예약, 멱등 처리, 만료 해제와 중복 해제 방지를 구현했다. 다음 단계는 결제와 용량 확보 및 경쟁 처리다.
2. 다중 센터와 예정 재고 할당을 추가하고 모의 결제, 출고 용량, 취소, 정상 입고, 배송 완료를 연결한다. 할당의 배송 기한·20km 경계, 결제 롤백, 주문부터 배송까지의 흐름을 검증한다.
3. 핵심 흐름과 **13개 테이블**의 회귀 검증을 통과한 뒤 입고 부족 우선권·작업 복구, 입고 지연·고객 간 교환, 부분 반품·보충을 순차적으로 추가한다. 핵심 13개에는 멱등 키와 배송 권역이 포함된다. 복구 작업과 품목별 반품 기록은 심화 단계의 추가 설계안이다.
4. JUnit Jupiter와 PostgreSQL Testcontainers로 상태 전이·락·롤백을 검증한 뒤, 동일 입력에서 거리 우선·출고 건수 우선·종합 평가를 비교한다. k6로 처리량·응답 시간·오류율을 측정할 계획이다.

기본 그리디는 출고 가능한 센터 수가 적은 상품부터, 동률이면 잔여 요청량 대비 가용 재고가 빠듯한 상품부터, 이후 상품 ID 순으로 처리한다. 날짜별 분할 계획과 마지막 날 일괄 계획을 비교하며, 품목을 배정할 때마다 후보와 용량을 재평가한다. 비교 대상이 제한된 휴리스틱이므로 가능한 모든 전량 조합이나 전역 최적성을 보장하지 않는다.

10분과 20km는 설계 기준이다. 평가 계수와 부하 조건은 초기 실험 설정이며, 할당 알고리즘의 성능은 아직 측정하지 않았다.

## 설계 문서

- [초기 기획 및 비즈니스 정책](docs/warehouse-allocation-planning.md)
- [모듈 및 클래스 설계](docs/design/class-design.md)
- [DB 및 상태 전이 설계](docs/design/db-state-design.md)
- [API 및 트랜잭션 설계](docs/design/api-transaction-design.md)
- [할당 알고리즘, 장애 복구 및 구현·테스트 계획](docs/design/allocation-recovery-test-plan.md)

설계 문서 간 기준이 충돌하면 할당·복구·테스트 계획의 **3-8~3-10**을 적용한다.
