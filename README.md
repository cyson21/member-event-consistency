# Member Event Consistency

[![CI](https://github.com/cyson21/member-event-consistency/actions/workflows/review-remediation.yml/badge.svg)](https://github.com/cyson21/member-event-consistency/actions/workflows/review-remediation.yml)

첫 로그인 보상, 포인트 차감, 한정 수량 쿠폰 발급을 구현한 Java/Spring 프로젝트입니다. 요청이 한꺼번에 들어와도 보상은 회원당 한 번만 지급하고, 포인트는 잔액 안에서만 차감하며, 쿠폰은 준비한 수량까지만 발급하도록 만들었습니다.

[로컬에서 실행하기](#로컬에서-실행하기) · [백엔드 테스트 명령](#백엔드-테스트)

## 풀려던 문제

잠금 하나로 모든 요청을 처리하면 서로 상관없는 회원이나 캠페인도 기다려야 합니다. 반대로 애플리케이션 코드에서 `if`로 기존 지급 여부만 확인하면 동시에 들어온 요청이 모두 그 조건을 통과할 수 있습니다. 그래서 회원이나 캠페인별로 잠금을 나누고, 최종 데이터는 PostgreSQL의 제약과 행 잠금으로 보호했습니다.

## 구조

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/readme-architecture-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/readme-architecture-light.svg">
  <img alt="회원 보상·쿠폰·포인트 처리: Redis 잠금과 쿠폰 발급 큐는 선택 사항입니다. PostgreSQL에서 중복 지급과 수량, 잔액을 확인하고, 보상 저장이 끝난 뒤에만 후속 작업을 실행합니다." src="docs/assets/readme-architecture-dark.svg">
</picture>

동시 요청은 시나리오별 서비스에서 처리합니다. PostgreSQL이 중복 지급과 잔액을 검사하며, 필요한 경우 Redisson 잠금을 추가로 사용합니다. 쿠폰 발급 요청은 RabbitMQ로 전달할 수도 있고, 보상 저장이 커밋된 뒤에는 리스너나 Outbox에 기록한 이벤트로 후속 작업을 처리합니다.

<details>
<summary>텍스트로 흐름 보기</summary>

```text
Concurrent requests -> Scenario service
                   -> PostgreSQL unique/check/FOR UPDATE/idempotency
                   -> optional Redisson lock by memberId or campaignId
Campaign command   -> RabbitMQ 인스턴스별 큐 -> 요청을 받은 인스턴스의 처리자 -> PostgreSQL
Reward commit      -> after-commit listener or Outbox follow-up
```

</details>

- 보상은 회원 ID(`memberId`), 쿠폰은 캠페인 ID(`campaignId`)를 기준으로 잠급니다.
- 첫 로그인 보상은 유니크 제약으로 중복 지급을 막습니다. 포인트는 행 잠금과 CHECK 제약으로 잔액을 보호하고, 같은 요청이 다시 오면 멱등 키 기록으로 중복 처리를 막습니다.
- Redis 잠금과 RabbitMQ는 요청을 처리하는 방식의 선택지입니다. 최종 데이터 정합성은 PostgreSQL이 보장하도록 했습니다.
- RabbitMQ 명령 큐에는 인스턴스마다 메시지 처리자 한 개를 둡니다. 같은 캠페인 요청이 여러 인스턴스로 들어와도 최종 발급 수량과 중복 여부는 PostgreSQL에서 검사합니다.

## 설계 선택과 이유

- **마지막 판단은 PostgreSQL이 합니다.** Redis는 같은 회원이나 캠페인의 작업이 겹치지 않도록 잠그고, RabbitMQ는 쿠폰 발급 요청을 인스턴스별 큐에 넣어 처리합니다. 두 방식 모두 여러 서버에 들어온 요청의 전체 처리 순서를 보장하지는 않습니다. 중복 지급·쿠폰 수량과 포인트 잔액은 DB에서 확인합니다.
- **보상 저장이 끝난 뒤에 후속 작업을 시작합니다.** 저장이 실패하면 후속 작업도 실행하지 않도록, 커밋 뒤에 리스너를 실행하거나 Outbox에 남긴 이벤트를 처리합니다.

## 실패 상황별 결과

| 상황 | 결과 |
|---|---|
| 첫 로그인 요청이 동시에 도착 | 보상과 후속 처리가 회원당 한 번만 기록됩니다 |
| 한정 수량 쿠폰에 발급 요청이 몰림 | 회원당 한 장씩, 정해진 전체 수량까지만 발급합니다 |
| 포인트 차감 요청이 겹치거나 다시 들어옴 | 잔액이 0 미만이 되지 않고, 같은 멱등 키로 두 번 차감되지 않습니다 |
| 쿠폰 사용과 만료 배치가 겹침 | 둘 중 하나만 성공합니다 |
| 잠금을 잡고 작업하던 중 오류가 나 트랜잭션이 롤백됨 | 잠금이 풀리고, 커밋 후 실행될 작업은 실행되지 않습니다 |

## 검증과 한계

- **PostgreSQL** — 유니크 제약으로 같은 회원의 보상 기록을 한 건만 남깁니다. 포인트 차감에는 행 잠금과 잔액 `CHECK` 제약을 씁니다. 잔액이 요청 한 건을 처리할 만큼만 남았을 때 두 건을 동시에 보내 한 건만 성공하는지 확인합니다. [보상 중복 지급 방지 코드](backend/src/main/java/com/example/consistency/reward/SqlRewardIssueRepository.java) · [보상 중복 지급 방지 테스트](backend/src/test/java/com/example/consistency/integration/FirstLoginRewardDbConcurrencyIT.java) · [포인트 차감 코드](backend/src/main/java/com/example/consistency/point/SqlPointSpendRepository.java) · [동시 포인트 차감 테스트](backend/src/test/java/com/example/consistency/integration/PointSpendDbConcurrencyIT.java)
- **Redis** — 작업이 길어지면 Redisson이 잠금 만료 시간을 자동으로 연장합니다. 같은 Redis에 연결한 두 클라이언트로, 처음 설정한 만료 시간이 지나도 다른 클라이언트가 잠금을 얻지 못하고 해제 후에는 얻을 수 있는지 확인했습니다. [잠금 획득과 해제 코드](backend/src/main/java/com/example/consistency/web/RedissonWatchdogLockExecutor.java) · [보상 잠금 테스트](backend/src/test/java/com/example/consistency/integration/RedisRewardLockIntegrationIT.java) · [캠페인 잠금 테스트](backend/src/test/java/com/example/consistency/integration/RedisCouponCampaignLockIntegrationIT.java)
- **RabbitMQ** — 쿠폰 3장에 발급 요청 8건을 보내면 3건만 발급되고 5건은 거절되는지 확인합니다. 같은 RabbitMQ에 연결된 애플리케이션 두 개가 서로 다른 큐에서 각자 받은 쿠폰 요청을 처리하는지 테스트합니다. 이때 재시도 횟수와 발급 결과도 확인합니다. [쿠폰 발급 요청을 큐에 보내는 코드](backend/src/main/java/com/example/consistency/web/CouponCampaignRabbitMqPublisher.java) · [쿠폰 발급 수량 통합 테스트](backend/src/test/java/com/example/consistency/integration/MvpLiveInfrastructureIT.java) · [다중 인스턴스 테스트](backend/src/test/java/com/example/consistency/integration/MvpLiveInfrastructureIT.java#L96)

### 확인한 방법

| 검증 | 확인한 내용 |
|---|---|
| PostgreSQL 통합 테스트 | 첫 로그인 보상의 유니크 제약, 포인트 차감 시 행 잠금과 음수 잔액 방지 제약을 실제 DB에서 확인 |
| RabbitMQ 통합 테스트 | PostgreSQL, Redis, RabbitMQ를 띄우고 쿠폰 발급 수량과 성공·거절 건수를 확인 |
| 규칙 위반 검사 | 보상, 쿠폰, 포인트 규칙 위반을 찾아내는지 검사하는 `InvariantCheckerTest` 7건 |

### 해 보지 않은 것

- Redis 잠금 통합 테스트는 한 JVM 안에서 서로 다른 클라이언트를 사용합니다. 여러 애플리케이션 프로세스의 경쟁이나 Redis 장애 전환은 검증 범위 밖입니다.
- RabbitMQ 명령 큐와 요청 추적 상태는 실행 중인 인스턴스에 속합니다. 인스턴스 재시작 뒤 대기 중인 요청을 복구하거나 인스턴스 간 처리 순서를 보장하는 기능은 구현 범위 밖입니다.
- Testcontainers 테스트는 데이터 처리 결과를 확인하기 위한 것입니다. 처리량, 지연 시간, 고가용성은 검증하지 않았습니다.
- 쿠폰 사용과 만료가 겹치는 경우는 서비스, SQL 테스트로만 확인했고, 모든 처리 경로를 실제 외부 서비스와 연결해 테스트하지는 않았습니다.
- 외부 보상 시스템 연동과 분산 트랜잭션은 구현하지 않았습니다.

[웹 포트폴리오에서 프로젝트 상세 보기](https://cyson21.github.io/projects/member-event-consistency/)

## 로컬에서 실행하기

아래 명령은 저장소 루트에서 실행합니다. 대시보드와 Node 스크립트에는 Node.js 22.12 이상(또는 24 LTS)이, 백엔드에는 JDK 17과 Maven이 필요합니다. `JAVA_HOME`을 JDK 17 경로로 설정하고, JDK의 `bin`을 `PATH`에 추가합니다. `java -version`, `javac -version`, `mvn -version`에서 모두 Java 17을 사용하는지 확인합니다.

### 대시보드

```bash
npm ci --prefix web
npm --prefix web run dev -- --host 127.0.0.1
```

터미널에 표시된 로컬 주소를 엽니다. 대시보드는 예제 데이터로 동작하므로 백엔드나 Docker가 필요하지 않습니다. 타입 검사와 빌드는 각각 `npm --prefix web test`, `npm --prefix web run build`로 실행합니다.

### 백엔드 테스트

```bash
mvn -f backend/pom.xml test
```

기본 테스트에는 PostgreSQL 마이그레이션 테스트도 포함돼 있습니다. Docker가 없으면 이 테스트는 건너뜁니다. PostgreSQL, Redis, RabbitMQ 컨테이너를 사용하는 `*IT`는 Docker 엔진이 실행 중인 상태에서 실행합니다.

```bash
mvn -f backend/pom.xml -Dtest='*IT' test
```

Docker를 사용할 수 없으면 일부 `*IT`는 건너뛰고 Redis 통합 테스트는 시작 단계에서 실패합니다. 통합 테스트가 모두 실행됐는지 Maven 요약에서 `Skipped: 0`과 실패·오류 0건을 확인합니다. 외부 서비스 없이 Java 시나리오와 SQL 호출 기록을 확인하려면 다음을 실행합니다.

```bash
node tools/runner/check-dependency-free-regression.mjs
```

### 백엔드 API와 스모크 테스트

외부에서 접근할 수 없고 기존 `mec-*` 컨테이너나 동일한 호스트 포트를 쓰는 서비스가 없는 테스트용 Docker 환경에서 실행합니다. 백엔드 이미지를 먼저 만들고 새 Compose 프로젝트 이름을 사용합니다. 아래 예시는 `mec-repro`입니다.

```bash
mvn -f backend/pom.xml -DskipTests spring-boot:build-image "-Dspring-boot.build-image.imageName=member-event-consistency-backend:local"
docker compose -p mec-repro -f infra/local/docker-compose.yml up -d
```

[로컬 헬스 엔드포인트](http://127.0.0.1:8080/actuator/health)에서 `UP`을 확인합니다. 다음 명령은 공개 요청 예제 11개를 읽습니다. `--dry-run`은 HTTP 요청을 보내지 않습니다.

```bash
node tools/runner/run-mvp-live-smoke.mjs --base-url http://127.0.0.1:8080 --dry-run
```

실제 API에 요청하려면 새 테스트 DB에서만 `--dry-run`을 빼고 실행합니다. 스모크 테스트는 보상·쿠폰·포인트 데이터를 변경합니다. 실행을 마치면 시작할 때 지정한 프로젝트 이름으로 종료합니다.

```bash
docker compose -p mec-repro -f infra/local/docker-compose.yml down
```

기본 포트와 서비스 구성은 [로컬 환경 구성 방법](infra/local/README.md)에서 확인할 수 있습니다.
