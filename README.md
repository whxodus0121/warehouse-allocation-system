# 다중 물류센터 주문·재고 할당 시스템

여러 물류센터에 분산된 재고를 주문에 배정한다. 배송 기한과 기존 구매 우선권을 지키면서 출고 건수, 배송 거리, 재고 편중과 센터별 출고 부하를 줄이는 것이 목표다.

**현재 상태 · DB 기반 · 개발용 초기 데이터 · 인증 기반 구현 및 통합 테스트 완료**

핵심 13개 테이블과 저장소, 개발 데이터, HTTP Basic 인증 기반을 구현했다. 주문 생성·재고 할당·결제 등 업무 기능은 다음 단계다.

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

인증 정보는 인증 객체에서 고객 ID로 해석한다. 향후 변경 요청에는 Basic 인증과 함께 위 세션(`-WebSession $authSession`) 및 `$csrf.headerName`에 해당하는 헤더의 토큰 값 `$csrf.token`을 전달한다. 고객은 주문·배송지 경로, 운영자는 입고·출고·검수·복구 경로에 접근할 수 있다. 실제 업무 API와 리소스 소유권 검사는 후속 구현이다.

HTTP Basic과 공유 개발 비밀번호는 로컬 테스트 전용이다. `local` 프로필은 기본적으로 루프백 주소에서 실행된다. 기본 프로필에서는 개발 계정과 인증 확인 API가 비활성화되고 health 외 보호 경로는 차단된다. 운영 DB와 개발 DB를 분리한다.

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
- 주문과 일반 상태는 JPA로 관리한다. 주문 상품은 주문과 함께 저장한다. 실물·예정 재고와 출고 용량은 JDBC로만 읽고 변경해 JPA 캐시와 DB 값이 어긋날 위험을 줄인다.
- JDBC 조건부 `UPDATE`는 잔여량 검사와 수량 증가를 한 문장으로 처리한다. 별도 조회 후 갱신하는 사이에 값이 바뀌는 문제를 줄이며, 변경 행 수가 0이면 확보되지 않은 것으로 판단할 수 있다.
- Docker 엔진을 실행한 상태에서 `.\gradlew.bat clean build`로 검증한다. Testcontainers에서 PostgreSQL 18.7을 실행한다. 기본 프로필 테스트는 `warehouse_test`를, 로컬 프로필 테스트는 별도 컨테이너의 `warehouse_dev`를 사용해 실제 개발 데이터와 분리한다. 테스트에는 Compose DB와 개발 비밀번호가 필요 없다.

### 검증 결과

2026년 12월 21일 전체 빌드에서 26건 통과, 실패·오류·건너뜀 각 0건을 확인했다.

| 테스트 | 건수 | 확인한 내용 |
| --- | ---: | --- |
| [스키마와 트랜잭션](src/test/java/com/warehouse/SchemaIntegrationTests.java) | 2 | 기본 프로필에서 V1만 적용, 핵심 13개 테이블, 재실행 시 추가 적용 0건, JPA와 JDBC의 동시 롤백 |
| [데이터 접근](src/test/java/com/warehouse/DatabaseIntegrationTests.java) | 14 | 주문 저장·재조회, 재고·용량 조건부 변경, 중복·수량·외래키·예약 출처 등 제약조건 |
| [HTTP 상태 확인](src/test/java/com/warehouse/WarehouseApplicationTests.java) | 2 | 실제 서버 HTTP 200 및 UP, 로컬 프로필 외 인증 확인 경로 차단 |
| [개발 기반](src/test/java/com/warehouse/LocalFoundationTests.java) | 8 | 초기 데이터·권역·날짜, 재마이그레이션, 기존 데이터 보호, 계정 매핑·해시, 실제 HTTP 인증·역할·CSRF |

별도 임시 Compose DB와 실행 JAR를 사용한 최초 기동·재기동에서도 인증 성공, 미인증 401, health UP, 시드 개수 유지, 변경한 재고 수량과 원래 입고 시각 보존을 확인했다.

### 후속 구현 및 검증

- 예정 재고 확보 시 입고 예정 시각이 지났는지, 준비·배송 시간을 포함해 납기를 지킬 수 있는지 재검증한다. 현재는 입고 상태와 예정 시각 존재 여부, 잔여량만 검사한다.
- 주문·예약·재고·출고 용량 변경 중 일부가 실패하면 전체가 롤백되는지 검증한다.
- 동일 멱등성 키로 요청이 동시에 들어와도 업무 처리가 한 번만 실행되는지 검증한다.
- 다중 스레드의 재고 경쟁에서 초과 예약 여부를 확인하고 교착 상태와 재시도를 검증한다.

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

1. 주문 생성, 실물 예약, 멱등 처리, 만료를 구현한다. 동시 주문의 초과 예약과 만료 중복 해제를 검사한다.
2. 다중 센터와 예정 재고 할당을 추가하고 모의 결제, 출고 용량, 취소, 정상 입고, 배송 완료를 연결한다. 할당의 배송 기한·20km 경계, 결제 롤백, 주문부터 배송까지의 흐름을 검증한다.
3. 핵심 흐름과 **13개 테이블**의 회귀 검증을 통과한 뒤 입고 부족 우선권·작업 복구, 입고 지연·고객 간 교환, 부분 반품·보충을 순차적으로 추가한다. 핵심 13개에는 멱등 키와 배송 권역이 포함된다. 복구 작업과 품목별 반품 기록은 심화 단계의 추가 설계안이다.
4. JUnit Jupiter와 PostgreSQL Testcontainers로 상태 전이·락·롤백을 검증한 뒤, 동일 입력에서 거리 우선·출고 건수 우선·종합 평가를 비교한다. k6로 처리량·응답 시간·오류율을 측정할 계획이다.

10분과 20km는 설계 기준이다. 평가 계수와 부하 조건은 초기 실험 설정이며, 할당 알고리즘의 성능은 아직 측정하지 않았다.

## 설계 문서

- [초기 기획 및 비즈니스 정책](docs/warehouse-allocation-planning.md)
- [모듈 및 클래스 설계](docs/design/class-design.md)
- [DB 및 상태 전이 설계](docs/design/db-state-design.md)
- [API 및 트랜잭션 설계](docs/design/api-transaction-design.md)
- [할당 알고리즘, 장애 복구 및 구현·테스트 계획](docs/design/allocation-recovery-test-plan.md)

설계 문서 간 기준이 충돌하면 할당·복구·테스트 계획의 **3-8~3-10**을 적용한다.
