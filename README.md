# Member Event Consistency

[![CI](https://github.com/cyson21/member-event-consistency/actions/workflows/review-remediation.yml/badge.svg)](https://github.com/cyson21/member-event-consistency/actions/workflows/review-remediation.yml)

로그인 보상, 한정 쿠폰, 포인트 차감에 요청이 몰려도 중복 지급이나 초과 차감을 막는 Java/Spring 프로젝트입니다.

## 풀려던 문제

여러 요청이 동시에 처리되면 같은 보상이 두 번 지급되거나 잔액보다 많이 차감될 수 있습니다.

## 구조

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/readme-architecture-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/readme-architecture-light.svg">
  <img alt="요청이 동시에 와도 첫 로그인 보상은 회원당 한 번만 지급하고, 쿠폰은 정해 둔 수량만 발급하며, 포인트는 잔액 안에서만 차감합니다." src="docs/assets/readme-architecture-dark.svg">
</picture>

<details>
<summary>기술별 처리 흐름</summary>

```text
Concurrent requests -> Scenario service
                   -> PostgreSQL unique/check/FOR UPDATE/idempotency
                   -> optional Redisson lock by memberId or campaignId
Campaign command   -> RabbitMQ 인스턴스별 큐 -> 요청을 받은 인스턴스의 처리자 -> PostgreSQL
Reward commit      -> after-commit listener or Outbox follow-up
```

</details>

## 설계 선택과 이유

- 같은 회원의 모든 요청을 한꺼번에 잠그면 서로 무관한 작업도 기다려야 합니다. Redis 잠금과 쿠폰 요청 큐는 필요한 곳에만 쓰고, 중복 지급·쿠폰 초과 발급·잔액 초과 차감은 PostgreSQL에서 막습니다.
- 보상 후속 작업은 저장이 성공한 뒤에만 실행합니다.

[설계 결정 기록(ADR): 지급·차감 규칙을 DB에서 지키는 이유](docs/adr/001-postgresql-consistency.md)

## 실패 상황별 결과

- 쿠폰 사용과 만료가 겹치면 둘 중 하나만 성공합니다.
- 저장에 실패하면 잠금을 풀고 후속 작업을 실행하지 않습니다.

## 검증과 한계

- 쿠폰 3장에 요청 8건 → 3건 발급, 5건 거절.
- 잔액이 한 건만 감당할 때 동시 차감 2건 → 1건 성공.

<details>
<summary>나머지 테스트 결과와 코드 보기</summary>

| 검증 | 로컬에서 확인한 결과 | 근거 |
|---|---|---|
| PostgreSQL | 첫 로그인 보상은 한 번만 지급. 동시 차감 두 건 중 한 건만 성공. | [보상 코드](backend/src/main/java/com/example/consistency/reward/SqlRewardIssueRepository.java) · [테스트](backend/src/test/java/com/example/consistency/integration/FirstLoginRewardDbConcurrencyIT.java) / [차감 코드](backend/src/main/java/com/example/consistency/point/SqlPointSpendRepository.java) · [테스트](backend/src/test/java/com/example/consistency/integration/PointSpendDbConcurrencyIT.java) |
| Redis | 같은 JVM의 두 클라이언트로 잠금 연장과 해제 후 재획득을 확인. | [잠금 코드](backend/src/main/java/com/example/consistency/web/RedissonWatchdogLockExecutor.java) · [회원 테스트](backend/src/test/java/com/example/consistency/integration/RedisRewardLockIntegrationIT.java) · [캠페인 테스트](backend/src/test/java/com/example/consistency/integration/RedisCouponCampaignLockIntegrationIT.java) |
| RabbitMQ | 쿠폰 3장에 요청 8건: 3건 발급, 5건 거절. 인스턴스별로 각자 큐에서 처리. | [발행 코드](backend/src/main/java/com/example/consistency/web/CouponCampaignRabbitMqPublisher.java) · [발급 테스트](backend/src/test/java/com/example/consistency/integration/MvpLiveInfrastructureIT.java) · [큐 테스트](backend/src/test/java/com/example/consistency/integration/MvpLiveInfrastructureIT.java#L96) |
| 규칙 검사 | 보상·쿠폰·포인트 규칙 위반을 잡는 테스트 7건. | [규칙 검사 테스트](backend/src/test/java/com/example/consistency/scenario/InvariantCheckerTest.java) |

RabbitMQ 큐는 인스턴스별로 운영하며, 재시작 뒤 대기 요청을 복구하지 않습니다.

</details>

[포트폴리오에서 프로젝트 상세 보기](https://cyson21.github.io/projects/member-event-consistency/) · [로컬에서 실행하기](#로컬에서-실행하기) · [백엔드 테스트 명령](#백엔드-테스트)

## 로컬에서 실행하기

저장소 루트에서 실행합니다. 백엔드는 JDK 17·Maven, 대시보드는 Node.js 22.12+ 또는 24 LTS가 필요합니다.

### 대시보드

<details>
<summary>실행 명령 보기</summary>

```bash
npm ci --prefix web
npm --prefix web run dev -- --host 127.0.0.1
```

터미널에 표시된 로컬 주소를 엽니다. 대시보드는 예제 데이터로 동작하므로 백엔드나 Docker가 필요하지 않습니다. 타입 검사와 빌드는 각각 `npm --prefix web test`, `npm --prefix web run build`로 실행합니다.

</details>

### 백엔드 테스트

<details>
<summary>테스트 명령 보기</summary>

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

</details>

### 백엔드 API와 스모크 테스트

<details>
<summary>API 실행과 확인 명령 보기</summary>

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

</details>
