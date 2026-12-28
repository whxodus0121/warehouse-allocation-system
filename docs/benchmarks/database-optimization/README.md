# PostgreSQL 보호량 조회와 인덱스 비교

원본 실험과 [후속 진단](diagnosis/README.md)은 Flyway 목표 버전을 3으로 고정한다. [C 구성의 실험 함수 비교](protection-comparison/README.md)와 [V4 마이그레이션 후 업무 함수 비교](protection-v4/README.md)는 서로 다른 컨테이너와 출력 경로를 사용한다.

## 질문과 가설

신규 주문이 센터·상품별 부족 예약을 보호할 때 어떤 인덱스가 조회 비용을 줄이는지, 보호량을 재고 행에 저장하면 읽기와 변경 비용이 어떻게 달라지는지 측정했다. 실험 전에는 SHORTFALL이 전체의 1%이므로 예약 부분 인덱스의 효과가 크고, 입고 이력의 80%가 RECEIVED이므로 입고 부분 인덱스의 공간 절감은 더 작을 것으로 예상했다. 저장 합계는 인기 키 조회 비용을 줄이는 대신 갱신과 시간 경과 처리가 더 필요하다는 가설을 세웠다.

## 재현과 통제

Java 21과 로컬 Docker가 준비된 저장소 루트에서 다음 명령을 차례로 실행한다. 기본값은 10,000건이다.

```powershell
.\gradlew.bat databaseOptimization -Preservations=10000
.\gradlew.bat databaseOptimization -Preservations=100000
.\gradlew.bat databaseOptimization -Preservations=1000000
```

[실행기](../../../src/benchmark/java/com/warehouse/benchmark/DatabaseOptimization.java) · [데이터 생성 SQL](../../../src/benchmark/java/com/warehouse/benchmark/shortfall.sql) · [표본 집계](../../../src/benchmark/java/com/warehouse/benchmark/DatabaseSamples.java)

- Windows 11 Home, Ryzen 5 5600 6코어 12스레드, OS 인식 RAM 15.93 GiB, Temurin 21.0.13.1, Gradle 8.14.9. Docker Desktop 엔진 29.10.2, 논리 CPU 12개, 메모리 7.72 GiB. 실험 JVM 힙 상한 384 MiB.
- PostgreSQL 18.7 Testcontainers에서 분포마다 새 컨테이너를 만들고 Flyway로 기존 [V1~V3](../../../src/main/resources/db/migration)를 적용한다. READ COMMITTED, shared_buffers 128 MB, work_mem 4 MB, effective_cache_size 4 GB, random_page_cost 4, fsync·synchronous_commit·full_page_writes on. 단일 JDBC 연결로 순차 실행한다. 업무 프로필과 개발 데이터는 사용하지 않는다.
- 크기와 분포별로 한 번 적재하고 ANALYZE 후 같은 데이터에서 인덱스만 교체한다. 데이터 생성과 사전 검증 시간은 표본에서 뺀다. 인덱스 순서는 규모와 분포에 따라 회전하며 조회·쓰기 순서는 고정 시드 301492로 섞는다. 인덱스 구성별로 한 묶음씩 실행하므로 순서 효과가 완전히 제거되지는 않는다.
- 조회는 동일성 검사와 워밍업 2회 후 15회, 별도 EXPLAIN은 워밍업 1회 후 7회, 인덱스 생성은 1회 후 3회, 쓰기는 3회 후 21회 측정한다. 중앙값·평균·최소·최대·올림 순위 P95·표본 변동계수(표본 표준편차/평균 × 100)를 기록한다. 평균 0이면 CV는 공란이다. 20회 미만에서는 P95가 최댓값이므로 긴 꼬리를 추정하기에 부족하다.
- JDBC 시간은 단조 시계로 호출부터 결과를 문자열로 읽을 때까지 측정한다. 결과 정렬·비교는 제외한다. EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)의 Planning Time, Execution Time, 최상위 버퍼 값은 별도 실행에서 수집한다. 계측 자체의 비용과 전송·변환 비용이 다르므로 두 시간을 빼서 네트워크 지연으로 해석하지 않는다.
- 플래너 설정을 강제하거나 캐시를 비우지 않았다. 준비·인덱스 생성·직전 쿼리의 영향이 남는다. Shared Read는 PostgreSQL 공유 버퍼로 읽은 블록으로 OS 캐시에 있었을 수 있다. 실행 계획의 부모와 자식 버퍼 수를 더하지 않는다.

## 데이터와 동등성

센터 10개 × 상품 10개다. 시드 0.301492로 예약을 섞고 1~5개씩 부여했다. 예약마다 주문과 상품 한 행을 연결했다. **1%는 결제 확정 주문의 활성 SHORTFALL, 99%는 취소된 실물 예약**이다. 취소 이력 비중이 높은 합성 분포이며 일반 입고 예약이 많이 남은 운영 데이터와 다를 수 있다. 균등은 100개 조합에 같은 건수를, 집중은 센터 1·상품 1에 절반을 놓고 잔여분을 다른 99개 조합에 순환 배분한다. 10,000건 집중 조건에서는 일부 조합에 부족분이 없다.

입고 건은 예약 수의 10%이며 80%는 입고 완료, 20%는 입고 예정이다. 아래 이력은 조합 하나의 RECEIVED 건수다. 활성 주문은 모두 기한 안에 있으며 예약 수와 수량을 구분한다. 지점 1과 2는 모두 상품 1을 조회한다. 균등 분포의 hot은 같은 좌표의 대조군이다.

| 건수·분포 | 조합별 입고 이력 | 센터 1 건수 | 센터 1 수량 | 센터 2 건수 | 센터 2 수량 |
|---|---:|---:|---:|---:|---:|
| 10000 균등 | 8 | 1 | 1 | 1 | 5 |
| 10000 집중 | 8 | 50 | 163 | 1 | 5 |
| 100000 균등 | 80 | 10 | 38 | 10 | 32 |
| 100000 집중 | 80 | 500 | 1514 | 6 | 10 |
| 1000000 균등 | 800 | 100 | 335 | 100 | 311 |
| 1000000 집중 | 800 | 5000 | 14975 | 51 | 148 |

모든 조합에서 기초 데이터로 별도 집계한 합계와 실제 함수를 대조했다. [V3 함수](../../../src/main/resources/db/migration/V3__protect_shipping_shortfalls.sql)는 CONFIRMED·SHIPPING을 미결제 PENDING보다 우선하고, 만료된 미결제 주문 및 납기 경과 주문을 제외한다. 복구 대상이 있으면 (미결제 여부, priority_at, 예약 ID) 순서상 자신보다 앞선 권리만 보호한다. 실험에서는 별도 롤백 거래에서 첫 청구의 자기 제외, SHIPPING 유지, 미결제로 바꿨을 때 선순위 결제분, 만료·기한 경과를 확인했다. 주문 상태만 바꾸는 정책 검사이므로 배송 전 과정 검증은 아니다.

실험 DB에만 inventory.protected_total을 추가해 모든 비교에서 같은 행 폭을 사용했다. 저장 합계는 시간 경과가 없는 신규 주문의 고정 상태에서만 비교한다. 활성 예약이 그대로여도 만료와 납기 경과로 보호량이 바뀌며, 자기 제외와 선순위 계산에는 정렬 정보가 필요하다. 단일 합계로 대체할 수 없다. 판매 경로에서 저장 합계를 신뢰하려면 시간 경계에 대한 원자적 보정 또는 조회 시 재검증, 원센터 동시 갱신, 복구 경로와의 일치 검사가 필요하다.

## 인덱스 구성

| 기호 | 예약 인덱스 | 입고 인덱스 |
|---|---|---|
| A | V1 일반 | 추가 없음 |
| B | V1 일반 | 일반 |
| C | V1 일반 + V2 부분 | V2 부분 |
| S | V1 일반 + V2 부분 | 추가 없음 |
| O | V1 일반 | V2 부분 |
| NONE | 비교 대상 없음 | 비교 대상 없음 |

V1의 idx_reservations_incoming_priority는 V2의 idx_shortfall_source와 동일한 (incoming_stock_id, priority_at, id) 순서여서 B에서 중복 생성하지 않았다. V2 부분 조건은 status='SHORTFALL'이다. 입고는 (warehouse_id, product_id, id) 순서로 idx_incoming_origin을 구성하며 부분 조건은 status='RECEIVED'이다. A는 V2 두 개만 뺀 업무 기준선이다. 100만 건 집중 조건에만 S·O와 V1 일반까지 제거한 NONE을 추가했다. PK·UNIQUE와 idx_incoming_product_arrival 등 다른 인덱스는 유지했다. A→C는 두 변경을 합친 효과이며 A→S, A→O가 각각의 단독 효과다.

## 조회 결과

아래 시간은 별도 표시가 없으면 JDBC 중앙값(ms)이다. 감소율은 (기준 시간 − 비교 시간) / 기준 시간 × 100이며 음수는 지연 증가다. 실제 신규 주문 함수의 세 번째 인수는 NULL이다. 후보 조회는 [기존 find SQL](../../../src/main/java/com/warehouse/allocation/AllocationCandidateRepository.java)을 소스에서 추출하고 상품 1, 공통 권역, 서울 기준 이틀과 NULL 복구 ID를 리터럴로 대입했다. 실물·예정 UNION ALL과 권역·용량 조인을 유지했다. Spring 객체 매핑, 선행 ID 조회·잠금과 할당 알고리즘은 포함하지 않는다. 후보 결과는 규모별로 60·420·4,020행이다. 각 규모의 후보 수가 달라 규모 간 차이에는 전송량도 포함된다. 실제 함수·본문·저장 합계 및 후보 두 방식의 결과를 정렬해 검증했다.

| 건수·분포 | A 함수 | B 함수 | C 함수 | A→C 감소 | A 후보 | B 후보 | C 후보 | A→C 감소 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 10000 균등 | 2.606 | 2.549 | 0.627 | 75.9% | 19.576 | 19.484 | 1.807 | 90.8% |
| 10000 집중 | 0.798 | 0.875 | 0.810 | -1.5% | 1.932 | 2.067 | 1.865 | 3.5% |
| 100000 균등 | 27.403 | 26.345 | 2.018 | 92.6% | 249.587 | 246.001 | 16.202 | 93.5% |
| 100000 집중 | 13.206 | 12.815 | 12.755 | 3.4% | 18.798 | 17.088 | 18.127 | 3.6% |
| 1000000 균등 | 340.825 | 327.871 | 5.617 | 98.4% | 3463.024 | 3405.670 | 52.186 | 98.5% |
| 1000000 집중 | 60.510 | 63.237 | 60.543 | -0.1% | 132.435 | 143.379 | 124.918 | 5.7% |

| 100만 집중 | 일반 함수 | 인기 함수 | 인기 함수 CV % | 후보 | 후보 CV % |
|---|---:|---:|---:|---:|---:|
| NONE | 68.007 | 112.813 | 4.85 | 715.056 | 2.67 |
| A | 8.086 | 60.510 | 5.29 | 132.435 | 8.60 |
| B | 8.149 | 63.237 | 4.43 | 143.379 | 8.16 |
| C | 5.528 | 60.543 | 6.07 | 124.918 | 6.18 |
| S | 7.818 | 60.595 | 6.75 | 135.693 | 6.84 |
| O | 7.324 | 983.819 | 1.07 | 1039.453 | 1.97 |

### 실행 계획에서 확인한 사실

실제 함수 호출은 외부 Result 노드만 보여 내부 접근 경로를 알 수 없었다. 아래 함수 서버 시간은 실제 호출의 EXPLAIN 중앙값이다. 본문 서버 시간은 pg_proc.prosrc에서 읽은 SQL에 동일한 bigint 인수를 넣어 별도 실행한 중앙값이다. 상수 치환에 따른 단순화와 함수 내부 계획 재사용 가능성 때문에 두 실행 경로는 달라질 수 있다. 접근 경로, 예약 예상/실제 행, 반복, 필터 제거 및 최상위 Hit/Read는 **첫 측정 본문 계획**에서 가져왔다. 하위 노드의 행과 필터 수는 루프당 값이다. 대시는 필드가 없는 경우다. 표는 각 분포의 센터 1·상품 1을 기준으로 한다.

| 건수·분포 | 구성 | 함수 서버 | 본문 서버 | 예약 접근 | 예상 | 실제 | 반복 | 필터 제거 | 입고 접근 | Hit | Read |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10000 균등 | A | 1.886 | 2.009 | Index Scan idx_reservations_incoming_priority | 100 | 100 | 1 | 9900 | Bitmap Heap Scan idx_incoming_product_arrival | 7308 | 0 |
| 10000 균등 | B | 1.998 | 1.932 | Index Scan idx_reservations_incoming_priority | 100 | 100 | 1 | 9900 | Bitmap Heap Scan idx_incoming_origin | 7281 | 0 |
| 10000 균등 | C | 0.074 | 0.087 | Index Scan idx_shortfall_source | 100 | 100 | 1 | — | Bitmap Heap Scan idx_incoming_origin | 116 | 0 |
| 10000 집중 | A | 0.354 | 0.215 | Index Scan idx_reservations_incoming_priority | 100 | 95 | 1 | 0 | Bitmap Heap Scan idx_incoming_product_arrival | 409 | 0 |
| 10000 집중 | B | 0.285 | 0.252 | Index Scan idx_reservations_incoming_priority | 100 | 95 | 1 | 0 | Bitmap Heap Scan idx_incoming_origin | 409 | 0 |
| 10000 집중 | C | 0.314 | 0.213 | Index Scan idx_shortfall_source | 100 | 95 | 1 | — | Bitmap Heap Scan idx_incoming_origin | 406 | 0 |
| 100000 균등 | A | 25.575 | 25.541 | Index Scan idx_reservations_incoming_priority | 1087 | 1000 | 1 | 99000 | Bitmap Heap Scan idx_incoming_product_arrival | 75227 | 0 |
| 100000 균등 | B | 24.625 | 25.574 | Index Scan idx_reservations_incoming_priority | 1087 | 1000 | 1 | 99000 | Bitmap Heap Scan idx_incoming_origin | 75215 | 0 |
| 100000 균등 | C | 1.332 | 1.539 | Index Scan idx_shortfall_source | 1087 | 1000 | 1 | — | Bitmap Heap Scan idx_incoming_origin | 4118 | 0 |
| 100000 집중 | A | 12.777 | 2.728 | Index Scan idx_reservations_incoming_priority | 947 | 995 | 1 | 0 | Bitmap Heap Scan idx_incoming_product_arrival | 4124 | 0 |
| 100000 집중 | B | 12.071 | 2.238 | Index Scan idx_reservations_incoming_priority | 947 | 995 | 1 | 0 | Bitmap Heap Scan idx_incoming_origin | 4101 | 0 |
| 100000 집중 | C | 12.291 | 2.391 | Index Scan idx_shortfall_source | 947 | 995 | 1 | — | Bitmap Heap Scan idx_incoming_origin | 4080 | 0 |
| 1000000 균등 | A | 335.843 | 348.979 | Index Scan idx_reservations_incoming_priority | 9467 | 10000 | 1 | 990000 | Bitmap Heap Scan idx_incoming_product_arrival | 716550 | 6230 |
| 1000000 균등 | B | 328.497 | 345.987 | Index Scan idx_reservations_incoming_priority | 9467 | 10000 | 1 | 990000 | Bitmap Heap Scan idx_incoming_origin | 716504 | 6132 |
| 1000000 균등 | C | 4.974 | 4.685 | Index Scan idx_shortfall_source | 9467 | 10000 | 1 | — | Bitmap Heap Scan idx_incoming_origin | 11656 | 0 |
| 1000000 집중 | NONE | 115.933 | 63.070 | Seq Scan  | 4078 | 3333.33 | 3 | 330000 | Bitmap Heap Scan idx_incoming_product_arrival | 36983 | 15571 |
| 1000000 집중 | A | 59.958 | 61.838 | Index Scan idx_reservations_incoming_priority | 9767 | 9995 | 1 | 0 | Bitmap Heap Scan idx_incoming_product_arrival | 39873 | 11347 |
| 1000000 집중 | B | 61.094 | 67.686 | Index Scan idx_reservations_incoming_priority | 9767 | 9995 | 1 | 0 | Bitmap Heap Scan idx_incoming_origin | 39642 | 11410 |
| 1000000 집중 | C | 59.964 | 60.643 | Index Scan idx_shortfall_source | 9767 | 9995 | 1 | — | Index Only Scan idx_incoming_origin | 39098 | 10953 |
| 1000000 집중 | S | 61.402 | 63.953 | Index Scan idx_shortfall_source | 9767 | 9995 | 1 | — | Bitmap Heap Scan idx_incoming_product_arrival | 39760 | 11516 |
| 1000000 집중 | O | 968.668 | 61.415 | Index Scan idx_reservations_incoming_priority | 9767 | 9995 | 1 | 0 | Index Only Scan idx_incoming_origin | 39536 | 10516 |

- **균등** · 100만 건 A의 예약 접근은 Seq Scan이 아니라 V1 일반 인덱스 스캔이었다. 필터에서 990,000행을 제거했다. C는 10,000건짜리 부분 인덱스를 사용했다. 후보 쿼리의 서버 실행 중앙값은 A 3,474.709ms, C 44.607ms, 계획 시간은 각각 0.425ms, 0.280ms였다. 후보 전체 Shared Read 중앙값도 64,992에서 0으로 달라졌다. JDBC 후보 중앙값 차이는 3,410.84ms로 A/B/C 비교 중 가장 컸다.
- **집중** · 100만 건 C 본문 Merge Join은 예상 77행, 실제 5,000행이었다. 입고에는 Index Only Scan, 예약에는 부분 인덱스를 썼다. A의 일반 예약 인덱스도 이 조건에서는 9,995행을 반환하고 필터 제거가 0이었다. A와 C의 인기 키 함수 JDBC 중앙값 차이는 0.033ms로 각 CV에 비해 작았다. 강제로 인덱스나 조인 방식을 선택하지 않았다.
- **개별 효과** · 집중 조건 NONE→A에서 후보가 715.056ms에서 132.435ms로 줄었다. A→S는 135.693ms, A→O는 1,039.453ms, A→C는 124.918ms였다. 입고 부분 인덱스만 둔 O는 예상 밖으로 느렸다. O의 인기 키 실제 함수 서버 실행은 968.668ms였지만 별도 본문은 61.415ms였다. 이 구성은 해당 컨테이너에서 첫 순서였다.

**해석과 불확실성** · 균등 데이터에서 취소 이력의 incoming_stock_id는 NULL이다. 병합 조인의 입력 순서와 종료 위치에 따라 일반 인덱스가 NULL 구간까지 읽는 비용이 달라질 수 있다. 집중 조건은 후속 주문·상품 조회가 많아져 예약 인덱스만 줄여도 이득이 작을 수 있다. O의 최초 측정에서는 함수 내부 계획을 수집하지 않았다. [별도 재적재와 순서 교차 진단](diagnosis/README.md)에서는 A·C·O 모두에서 일반 계획이 자기 예약을 반복 탐색했다. 최초 지연을 특정 인덱스 탓으로 단정할 근거는 없다.

## 공간 및 쓰기

대상 KiB는 비교하는 세 이름의 인덱스만 합친 pg_relation_size다. 나머지 공통 인덱스는 제외했다. 일반 CREATE INDEX는 실행마다 재생성하며 JDBC 중앙값(ms)에 자동 커밋이 포함된다. 쓰기 열은 한 문장으로 32행을 처리한 JDBC 중앙값(ms)이다. 예약 INSERT는 사전 생성한 주문 상품에 부족분을 추가하고 UPDATE는 별도 준비한 부족분을 취소 상태로 바꾼다. 입고 INSERT는 완료 이력을 추가하고 UPDATE는 예정 건을 완료로 바꾼다. 인덱스 유지 비용을 보기 위한 테이블별 SQL이며 업무 절차 전체를 재현하지 않는다.

| 건수·분포 | 구성 | 대상 KiB | V1 생성 | 예약 부분 생성 | 입고 생성 | 예약 INSERT | 예약 UPDATE | 입고 INSERT | 입고 UPDATE |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10000 균등 | A | 416 | 8.047 | — | — | 1.080 | 1.038 | 0.871 | 0.728 |
| 10000 균등 | B | 472 | 8.468 | — | 1.935 | 1.054 | 1.129 | 1.061 | 0.858 |
| 10000 균등 | C | 480 | 8.386 | 2.265 | 2.042 | 1.172 | 1.160 | 1.009 | 0.861 |
| 10000 집중 | A | 416 | 8.297 | — | — | 0.999 | 1.061 | 0.926 | 0.716 |
| 10000 집중 | B | 472 | 9.211 | — | 1.752 | 1.065 | 1.049 | 0.951 | 0.821 |
| 10000 집중 | C | 480 | 7.899 | 2.248 | 1.919 | 1.061 | 1.081 | 0.960 | 0.827 |
| 100000 균등 | A | 3992 | 94.790 | — | — | 1.219 | 1.337 | 1.043 | 0.862 |
| 100000 균등 | B | 4408 | 102.701 | — | 7.868 | 1.089 | 1.099 | 1.000 | 0.917 |
| 100000 균등 | C | 4384 | 87.100 | 20.089 | 5.159 | 1.092 | 1.168 | 0.999 | 0.810 |
| 100000 집중 | A | 3992 | 97.403 | — | — | 1.087 | 1.036 | 0.901 | 0.763 |
| 100000 집중 | B | 4408 | 90.400 | — | 6.656 | 1.095 | 1.033 | 0.957 | 0.836 |
| 100000 집중 | C | 4384 | 86.310 | 19.574 | 5.319 | 1.150 | 1.250 | 0.975 | 0.875 |
| 1000000 균등 | A | 39688 | 886.038 | — | — | 1.063 | 1.076 | 0.964 | 0.773 |
| 1000000 균등 | B | 43680 | 800.794 | — | 61.664 | 1.034 | 1.045 | 0.949 | 0.829 |
| 1000000 균등 | C | 43304 | 811.268 | 64.672 | 54.658 | 1.164 | 1.214 | 1.009 | 0.941 |
| 1000000 집중 | NONE | 0 | — | — | — | 0.988 | 1.054 | 0.904 | 0.763 |
| 1000000 집중 | A | 39688 | 777.013 | — | — | 0.971 | 1.028 | 0.875 | 0.702 |
| 1000000 집중 | B | 43680 | 800.955 | — | 53.869 | 1.068 | 1.019 | 0.936 | 0.788 |
| 1000000 집중 | C | 43304 | 787.085 | 85.709 | 48.217 | 1.213 | 1.267 | 1.042 | 1.030 |
| 1000000 집중 | S | 40104 | 785.550 | 88.325 | — | 1.068 | 1.131 | 0.873 | 0.753 |
| 1000000 집중 | O | 42888 | 816.312 | — | 54.617 | 0.979 | 0.973 | 0.931 | 0.773 |

100만 건 균등에서 C는 A 대비 3,616KiB를 더 썼다. 예약 부분 인덱스는 416KiB, 입고 부분 인덱스는 3,200KiB였다. B는 입고 일반 인덱스만 3,992KiB를 추가했다. C의 예약 INSERT·UPDATE는 각각 1.164ms와 1.214ms로 A보다 약 0.10ms와 0.14ms 길었다. DDL 3회 표본이나 짧은 쓰기의 차이로 운영 배포 비용을 확정할 수 없다.

## 실시간 합계와 저장 합계

현재 인덱스 C에서 비교했다. 센터 2를 일반 키로 사용하고 센터 1은 집중 분포에서만 인기 키다. 단건 저장 방식은 재고 PK가 아닌 센터·상품 UNIQUE 키로 protected_total을 조회한다. 후보는 보호량 함수 부분만 컬럼으로 바꿨다.

| 건수·분포 | 일반 함수 | 일반 저장 | 센터 1 함수 | 센터 1 저장 | 감소 | 후보 함수 | 후보 저장 | 감소 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 10000 균등 | 0.606 | 0.496 | 0.627 | 0.494 | 21.3% | 1.807 | 1.131 | 37.4% |
| 10000 집중 | 0.600 | 0.479 | 0.810 | 0.496 | 38.7% | 1.865 | 0.984 | 47.2% |
| 100000 균등 | 1.960 | 0.513 | 2.018 | 0.534 | 73.5% | 16.202 | 2.020 | 87.5% |
| 100000 집중 | 1.029 | 0.539 | 12.755 | 0.526 | 95.9% | 18.127 | 2.142 | 88.2% |
| 1000000 균등 | 5.802 | 0.601 | 5.617 | 0.607 | 89.2% | 52.186 | 9.757 | 81.3% |
| 1000000 집중 | 5.528 | 0.646 | 60.543 | 0.547 | 99.1% | 124.918 | 14.132 | 88.7% |

**변경 비용** · 아래 값은 부족 권리 한 건에 대한 JDBC 구간(ms)이다. 생성은 기존 청구를 측정 전에 제거한 뒤 예약과 복구 작업을 삽입한다. 취소는 예약·작업·주문 상품·주문을 변경한다. 복구는 원센터에서 성공한다고 두고 기존 예약·작업 종료, 재고 및 용량 반영, 배송과 새 확정 예약 생성을 포함한다. 저장 구현은 같은 거래에서 원센터 재고 행을 한 번 더 갱신한다. 각 실행에서 실제 함수의 결과와 기대 수량을 검사하고 저장 방식은 변경한 컬럼까지 대조한다. 전체 잠금·재시도·재할당 계산은 제외했다.

| 건수·분포 | 생성 실시간 | 저장 | 취소 실시간 | 저장 | 복구 실시간 | 저장 |
|---|---:|---:|---:|---:|---:|---:|
| 10000 균등 | 1.096 | 1.587 | 2.096 | 2.501 | 3.243 | 3.739 |
| 10000 집중 | 1.053 | 1.466 | 1.911 | 2.403 | 3.015 | 3.562 |
| 100000 균등 | 1.126 | 1.608 | 1.994 | 2.503 | 3.167 | 3.675 |
| 100000 집중 | 1.249 | 1.758 | 2.213 | 2.685 | 3.522 | 3.905 |
| 1000000 균등 | 1.193 | 1.795 | 2.270 | 2.779 | 3.546 | 4.136 |
| 1000000 집중 | 1.294 | 1.936 | 2.268 | 2.776 | 3.756 | 4.178 |

각 변경과 32행 실험은 준비 후 타이머를 시작하고 검증과 ROLLBACK은 측정에서 제외했다. 같은 논리 상태로 돌아가지만 시퀀스 증가·죽은 튜플·WAL·캐시와 자동 VACUUM 영향은 남는다. 따라서 커밋 내구성 비용을 포함한 처리량과 다르다. 저장 값은 실제 데이터를 변경하지 않는 실험 거래에서만 비교했다.

## 판단과 후속 검증

- **현재 부분 인덱스 유지**를 권한다. 균등 조건의 필터 비용 절감이 컸다. 집중 조건에서 자기 예약을 반복 탐색하는 계획은 부분 인덱스만으로 막을 수 없다. 이 실험은 V1 일반 인덱스가 필요한 정상 입고 경로를 측정하지 않아 V1 제거 근거로 쓸 수 없다.
- **저장 합계의 운영 적용은 보류**한다. 100만 건 집중에서 인기 키 단건 조회는 60.543→0.547ms, 후보 조회는 124.918→14.132ms였다. 같은 조건에서 생성·취소·복구 중앙값은 저장 방식이 각각 약 0.64·0.51·0.42ms 길었다. 이는 한 연결에서 별도 UPDATE를 추가한 비용이다. 인기 재고 행의 동시 갱신 경합이나 시간 경과로 인한 재계산은 반영하지 않았다.
- 실제 권역별 후보 수와 조회·쓰기 비율을 확보한 후 시간 만료 보정 및 원센터 보호량 변경을 포함한 경합 실험을 권한다. 복구 우선순위 경로는 실시간 원본 계산과의 차등 검증이 필요하다. 데이터 분포당 한 번 적재했으며 반복 표본은 독립 서버 재현이 아니다. 단일 DB SQL 결과를 주문 API 지연이나 통계적으로 유의한 운영 개선율로 일반화하지 않는다.

## 결과 파일

세 Gradle 실행은 각각 25초, 50초, 9분 29초였다. JVM 내 컨테이너 기동부터 종료까지는 14.346초, 48.734초, 567.497초다. 데이터 적재와 ANALYZE에 소요된 시간은 균등/집중 순으로 0.957/0.786초, 4.396/4.524초, 42.855/41.158초였다.

실행 결과는 `build/database-optimization/{예약 수}-{uniform|skew}/`에 생성된다. 같은 크기로 다시 실행하거나 clean을 수행하기 전에 보관한다. runs는 구성·연산·지표·반복별 값, summary는 해당 지표의 분포다. 같은 EXPLAIN에서 여러 지표를 얻으므로 CSV 행 수는 독립 실행 수와 다르다. plans는 구성·연산별 첫 번째 본 측정 JSON을 원문으로 묶은 배열이며 nodes는 해당 계획의 경로별 필드다. targets는 센터·상품별 기준 데이터, settings는 SHOW 결과다.

| 데이터 | 반복값 | 요약 | 실행 계획 | 노드 | 대상 | DB 설정 |
|---|---|---|---|---|---|---|
| 10000-uniform | [runs.csv](10000-uniform/runs.csv) | [summary.csv](10000-uniform/summary.csv) | [plans.json](10000-uniform/plans.json) | [nodes.csv](10000-uniform/nodes.csv) | [targets.csv](10000-uniform/targets.csv) | [settings.txt](10000-uniform/settings.txt) |
| 10000-skew | [runs.csv](10000-skew/runs.csv) | [summary.csv](10000-skew/summary.csv) | [plans.json](10000-skew/plans.json) | [nodes.csv](10000-skew/nodes.csv) | [targets.csv](10000-skew/targets.csv) | [settings.txt](10000-skew/settings.txt) |
| 100000-uniform | [runs.csv](100000-uniform/runs.csv) | [summary.csv](100000-uniform/summary.csv) | [plans.json](100000-uniform/plans.json) | [nodes.csv](100000-uniform/nodes.csv) | [targets.csv](100000-uniform/targets.csv) | [settings.txt](100000-uniform/settings.txt) |
| 100000-skew | [runs.csv](100000-skew/runs.csv) | [summary.csv](100000-skew/summary.csv) | [plans.json](100000-skew/plans.json) | [nodes.csv](100000-skew/nodes.csv) | [targets.csv](100000-skew/targets.csv) | [settings.txt](100000-skew/settings.txt) |
| 1000000-uniform | [runs.csv](1000000-uniform/runs.csv) | [summary.csv](1000000-uniform/summary.csv) | [plans.json](1000000-uniform/plans.json) | [nodes.csv](1000000-uniform/nodes.csv) | [targets.csv](1000000-uniform/targets.csv) | [settings.txt](1000000-uniform/settings.txt) |
| 1000000-skew | [runs.csv](1000000-skew/runs.csv) | [summary.csv](1000000-skew/summary.csv) | [plans.json](1000000-skew/plans.json) | [nodes.csv](1000000-skew/nodes.csv) | [targets.csv](1000000-skew/targets.csv) | [settings.txt](1000000-skew/settings.txt) |
