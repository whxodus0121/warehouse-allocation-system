# 다중 물류센터 주문·재고 할당 시스템

[![CI](https://github.com/whxodus0121/warehouse-allocation-system/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/whxodus0121/warehouse-allocation-system/actions/workflows/ci.yml)

여러 센터의 실물 재고와 입고 예정 물량을 고객의 배송 기한 안에 배정하는 주문 시스템이다. 가까운 센터에 재고가 있어도 그날 출고 용량이 부족할 수 있다. 결제 후 실제 입고량이 줄어들면 이미 확보했던 고객의 우선권도 지켜야 한다.

주문 생성부터 임시 예약, 만료, 모의 결제, 입고와 부족분 복구, 미출고 수량 취소, 분할 출고와 배송 완료까지 구현했다. 고객과 운영자는 REST API를 사용한다. 외부 결제망과 운송사는 연결하지 않는다.

## 핵심 결과

| 질문 | 확인한 결과 | 적용한 결정 |
|---|---|---|
| 재고가 한 행에 몰려도 낙관적 락이 유리한가? | 110만 요청 실험에서 작업자 50명·재고 충분 조건의 낙관적 락 성공률은 1행 45.29%, 1만 행 100% | 다중 재고는 후보를 잠근 뒤 계획을 계산하고 조건부 갱신으로 검증 |
| 부족분 보호량 조회가 왜 1초까지 걸리는가? | 집중 분포의 Generic Plan에서 반복 탐색을 제거해 신규 주문 조회 중앙값 **1,060.89 → 76.41ms** | Flyway V4로 함수 교체, 실시간 집계 유지 |
| 주문마다 비밀번호를 검증해야 하는가? | 목표 125 RPS에서 로그인 후 주문 P95 **1,094.55 → 27.88ms** | 서버 메모리 세션과 고객 존재 여부 재확인 |
| 예약할 재고만 잠그면 항상 빠른가? | 후보만 겹칠 때 전량 확보 **67.0 → 158.1건/초**. 동일 인기 상품에서는 감소 | 전체 후보 잠금 유지, 선택적 잠금은 실험 전용 |

## 시스템 구조

```mermaid
flowchart TB
    Client[고객과 운영자] --> Auth
    subgraph App[Spring Boot 애플리케이션]
        Auth[Spring Security 세션과 CSRF] --> API[주문 및 물류 API]
        API --> Tx[업무별 트랜잭션]
        Jobs[만료와 재할당 스케줄러] --> Tx
        Tx --> Plan[할당 및 결제 계획 계산]
        Tx --> JPA[JPA 주문과 예약 저장]
        Tx --> SQL[JDBC 행 잠금과 조건부 갱신]
        Auth --> Metrics[Actuator 상태와 지표]
    end
    JPA --> DB[(PostgreSQL)]
    SQL --> DB
    Flyway[Flyway V1~V4] --> DB
```

기능별 패키지를 한 프로세스에 배치했다. [호출 관계](docs/design/class-design.md)와 [14개 업무 테이블 및 상태 전이](docs/design/db-state-design.md)는 별도 문서에 정리했다. Hibernate는 기동 시 매핑을 검증한다.

## 기술과 선정 이유

| 기술 | 선정 이유 |
| --- | --- |
| Java 21 · Spring Boot 4.1.3 · Gradle Wrapper 8.14.9 | 실행·빌드 버전을 고정해 개발 환경과 CI에서 같은 기준으로 검증한다. |
| 모듈러 모놀리스 | 주문·재고·할당·출고의 책임을 구분하고, 핵심 상태 변경을 단일 애플리케이션과 DB 트랜잭션으로 처리한다. |
| PostgreSQL 18.7 · Flyway | 재고와 용량의 제약조건 및 동시 갱신을 DB에서 다루고, 같은 스키마 변경을 재현한다. |
| Spring Data JPA · Spring JDBC | 주문과 상태 저장에는 JPA를 사용하고, 재고와 용량에는 JDBC 조건부 갱신을 사용한다. 같은 트랜잭션에서 두 변경이 함께 롤백되는지 검증한다. |
| Spring Security · HttpSession | 로컬 계정의 인증 및 역할 경계를 구성하고 고객 ID를 인증 주체에서 해석한다. |
| Docker Compose · Testcontainers | 개발 DB를 유지하면서 테스트 실행 시 독립적인 실행 환경을 구성한다. |

## 주문 한 건이 처리되는 과정

1. **주문 생성** · 고객이 `POST /api/v1/orders`로 배송지와 상품별 수량을 보낸다. 세션의 고객 ID로 배송지 소유권을 확인하고 상품명·단가·배송지를 주문에 복사한다. 서버가 금액을 계산한다.
2. **후보 비교** · 기본 배송 권역에서 전량을 확보할 수 없을 때만 등록된 대체 센터로 넓힌다. 명시한 기한은 유지한다. 미지정이면 서울 기준 아직 지나지 않은 당일·익일 20시 계획을 비교한다. 총 확보량과 완전 확보 상품 수를 먼저 보고, 거리 합에 추가 출고 한 건당 20km를 더해 비용을 비교한다. 같은 센터도 출고일이 다르면 별도 출고다.
3. **임시 예약** · 확보한 수량만 `HELD`로 기록한다. 계획 안에서는 날짜별 출고 용량을 공유하되 아직 차감하지 않는다. 부분 확보와 미확보도 `201 Created`인 `PENDING` 주문이다. 응답의 확보량·부족량과 `paymentAvailable`을 확인해야 한다.
4. **결제 또는 만료** · 최초 주문 생성 후 10분이 지나면 결제할 수 없다. 결제는 주문 잠금 직후 DB 시각으로 검사하므로 만료 작업이 늦어도 기한은 늘지 않는다. 준비 시간과 배송 가능성을 다시 확인하고, 기존 배정을 유지할 수 없는 수량만 다른 적격 센터로 나눈다. 전량과 용량을 확보하고 모의 승인을 받으면 주문을 확정하고 배송을 준비한다.
5. **입고와 복구** · 실제 입고량만 실물에 더한다. 예약보다 적게 들어오면 결제 확정분부터 배분하고 같은 상태에서는 우선 시각과 예약 ID를 따른다. 부족량은 `SHORTFALL`로 분리하고 복구 작업을 같은 거래에 등록한다. 우선권은 원센터의 같은 상품에 한정한다. 배송 중인 주문의 미출고분도 보호한다.
6. **취소와 배송** · 취소는 미확보·부족분부터 처리하고 실제 확보분에 대해서만 재고와 미사용 용량을 반환한다. 서울 기준 예정 출고일에 실물과 예약량을 함께 차감한다. 배송 완료 시 재고를 다시 차감하지 않는다. 모든 품목에서 배송 완료량이 주문량에서 취소량을 뺀 값과 일치해야 주문이 완료된다.

## 트랜잭션과 장애 복구

[OrderService](src/main/java/com/warehouse/order/OrderService.java)가 입력을 정규화하고 후보 ID를 수집한다. [OrderCreationTransaction](src/main/java/com/warehouse/order/OrderCreationTransaction.java)은 READ COMMITTED에서 멱등 키를 선점한 뒤 재고를 잠그고 최신 보호량과 가용량을 다시 읽는다. 주문·품목·재고·예약·응답은 함께 커밋한다. 동일 요청은 저장 응답을 반환하고 같은 키로 내용을 바꾸면 409를 반환한다.

기존 행은 업무에 필요한 대상만 **주문 → 주문 상품 → 입고 예정 → 실물 → 출고 용량 → 예약 → 배송 → 재할당 작업** 순으로 잠근다. 같은 종류는 ID 오름차순이다. 잠금 대상이 바뀌거나 교착이 발생하면 롤백하고 새 거래에서 최초 포함 최대 3회 시도한다. 만료와 재할당은 건별 독립 거래로 처리한다. 재할당이 성공하면 확보 결과와 작업 완료를 함께 저장한다.

[실제 장애 실험 5건](docs/design/fault-recovery.md)에서 자식 JVM을 커밋 전에 종료해 원복과 잠금 해제를, 커밋 후 HTTP 응답 전에 종료해 재로그인과 동일 키 응답 재사용을 확인했다. PostgreSQL 연결 종료 후 풀 연결 교체, 역순 잠금으로 발생시킨 `40P01`의 거래 재시도, 재기동 후 미완료 작업의 단일 복구도 확인했다. DB 자체의 COMMIT 확인 응답 유실과 서버 장애 조치는 검증하지 않았다.

## 성능 실험과 선택 근거

### 한 행의 경쟁과 다중 재고 예약

[예비 실험](docs/benchmarks/inventory-pilot/README.md) 이후 [본 실험](docs/benchmarks/inventory-main/README.md)에서 조건부 UPDATE, 비관적 락, 버전 기반 낙관적 락, 비관적 락과 조건부 UPDATE 병행을 비교했다. 재고 충분 90만 건에서 조건부 UPDATE가 9개 조건 중 7개에서 성공 처리량이 가장 높았다. 낙관적 락은 충돌 시 최대 5회 시도해 거래 시도 수가 많아도 성공 수가 적을 수 있다. 부족 20만 건에서는 매회 100개가 예약돼 품절 응답 속도와 확보 속도를 구분했다.

실제 주문에서는 여러 센터의 재고와 출고 가능성을 함께 평가한다. 계산 중 잠근 재고의 변경을 막는 대신 잠금 보유 시간이 늘어난다.

### 부족분 보호량 조회

예약 1만·10만·100만 건에서 인덱스를 비교했다. 100만 건 균등 분포에서 후보 조회 중앙값은 일반 복합 인덱스 3,405.67ms, 업무 인덱스 구성 52.19ms였다. 만료·납기와 복구 순위를 저장 합계 하나로 표현할 수 없어 실시간 집계를 유지했다.

약 1초가 걸린 인기 상품 조회를 재현하면서 Generic Plan에서 자기 예약 탐색이 2,500만 회의 필터 비교를 유발하는 경로를 확인했다. 최초 측정 당시 함수 내부 계획은 남아 있지 않다. V4는 자기 예약 조회를 비상관 서브쿼리로 분리한다. 업무 인덱스 C, 100만 건 집중 분포의 Generic Plan에서 신규 보호량 조회 중앙값은 1,060.89 → 76.41ms, 중간 순위 복구는 1,150.03 → 80.24ms였다. 단일 연결 SQL 측정이며 전체 주문 처리량을 나타내지 않는다.

[인덱스·저장 합계 비교](docs/benchmarks/database-optimization/README.md) · [내부 계획 진단](docs/benchmarks/database-optimization/diagnosis/README.md) · [V3·V4 업무 함수 비교와 재현 방법](docs/benchmarks/database-optimization/protection-v4/README.md)

### 주문 API와 잠금 범위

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

인증 비교와 잠금 비교는 각각 30초씩 3회 측정한 중앙값이다. 한 호스트에서 서버·DB·k6가 경쟁했고 발행 누락이 있었다. 잠금 SQL 시간에는 실행과 통신이 포함되며 순수 대기 시간은 측정하지 않았다.

## 로컬 실행

JDK 21과 Docker Compose를 사용할 수 있는 Docker 엔진이 필요하다. 저장소 루트의 PowerShell 7에서 개발 DB 및 계정 비밀번호를 입력한다.

```powershell
$env:POSTGRES_PASSWORD = Read-Host "개발 DB 비밀번호" -MaskInput
$env:DEV_CUSTOMER_PASSWORD = Read-Host "개발 고객 비밀번호" -MaskInput
$env:DEV_OPERATOR_PASSWORD = Read-Host "개발 운영자 비밀번호" -MaskInput
docker compose up -d --wait db
.\gradlew.bat bootRun --args='--spring.profiles.active=local'
```

최초 시드는 빈 개발 DB에만 적용한다. 고객·운영자 비밀번호는 서로 다르게 UTF-8 기준 12~72바이트로 설정한다. 로컬 합성 계정 `customer001`~`customer100`은 고객용 비밀번호를 공유하고 운영자는 `operator`를 사용한다. 기본 프로필에서는 개발 인증을 차단한다.

- 다른 터미널에서 `Invoke-RestMethod http://127.0.0.1:8080/actuator/health`로 상태를 확인한다. 종료 시 앱을 중단하고 `docker compose stop db`를 실행한다.
- `GET /csrf` → `POST /api/v1/auth/login` → 새 토큰 발급 순으로 진행한다. 이후 같은 세션과 새 토큰을 사용하고 업무 변경 요청마다 고유한 `Idempotency-Key`를 보낸다. 세션 비활성 만료는 30분이다.
- [실행 예제와 API 계약](docs/design/api-transaction-design.md#10-로컬-실행) · [운영자 전용 지표](docs/design/api-transaction-design.md#운영자-지표-조회)

## 회귀 검증

테스트는 개발 DB와 분리한 PostgreSQL 18.7 Testcontainers를 사용한다.

```powershell
.\gradlew.bat build compileBenchmarkJava lockTrialTest faultTest --rerun-tasks --max-workers=1 --no-daemon
```

일반 234건, 선택적 잠금 10건, 장애 복구 5건으로 총 249건이다. CI는 main 푸시·대상 PR·수동 실행에서 같은 범위를 확인한다. 장시간 성능 실험은 실행하지 않는다. [검증 기록과 테스트별 범위](docs/design/allocation-recovery-test-plan.md#검증-결과)에서 이전 단계의 결과와 현재 집계를 구분했다.

## 한계와 후속 과제

할당은 제한된 계획을 비교하는 휴리스틱이다. 전역 최적을 보장하지 않는다. 다중 서버의 세션 공유, 실제 결제 승인과 보상, 지연 입고에 따른 고객 동의, 출고 일정 변경과 반품은 후속 과제다. [초기 기획](docs/warehouse-allocation-planning.md)은 배경과 대안을 기록한다. 현재 정책과 복구 절차는 [할당·복구 설계](docs/design/allocation-recovery-test-plan.md)를 참조한다.
