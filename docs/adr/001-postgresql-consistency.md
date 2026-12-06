# ADR 001. 지급·차감 규칙은 PostgreSQL에서 지킨다

상태: 채택 · 현재 구현을 기준으로 정리

## 배경

첫 로그인 보상은 회원당 한 번, 한정 쿠폰은 정해진 수량까지만 지급해야 한다. 포인트 차감은 잔액을 넘거나 같은 요청으로 두 번 처리되면 안 된다. 요청이 겹치면 애플리케이션에서 먼저 조회하는 것만으로는 두 요청이 같은 상태를 보고 진행할 수 있다.

## 결정

- **PostgreSQL을 최종 기준으로 삼는다.** 첫 로그인 보상은 회원과 보상 종류의 고유 제약으로, 쿠폰은 DB에서 발급 수량과 중복 여부를 검사해 막는다. 포인트 차감은 계좌 행을 잠그는 방식과 잔액이 충분할 때만 갱신하는 방식을 비교한다. 같은 요청을 다시 처리하지 않도록 요청 식별 키를 쓰는 방식도 따로 구현했다.
- **Redis 잠금과 RabbitMQ 큐는 필요한 경로에만 둔다.** Redis는 보상에서는 회원별, 쿠폰에서는 캠페인별로 잠가 DB에 동시에 몰리는 요청을 줄인다. RabbitMQ는 한정 쿠폰 요청을 인스턴스별 큐에 담아 처리한다. 어느 경로로 요청이 들어와도 최종 규칙은 DB에서 지킨다.

## 대안과 비용

| 대안 | 판단 |
| --- | --- |
| 회원의 모든 요청에 같은 잠금 적용 | 규칙을 한 곳에서 제어하기 쉽지만, 같은 회원의 서로 무관한 작업도 앞 요청이 끝날 때까지 기다린다. |
| Redis 잠금이나 큐 순서만 신뢰 | 처리 순서를 조절할 수는 있지만, 인스턴스별 큐는 서버 전체의 순서를 보장하지 않는다. 지급·차감의 마지막 판단을 DB 밖으로 옮기지 않는다. |
| PostgreSQL만 사용 | Redis나 큐 없이도 규칙을 지킬 수 있어 비교의 기준으로 남겼다. 보조 경로를 쓰면 잠금 대기나 큐 지연이 생기고, 현재 쿠폰 큐는 재시작 후 대기 요청을 복구하지 않는다. |

## 확인한 범위

- PostgreSQL 통합 테스트: [첫 로그인 보상 중복 방지](../../backend/src/test/java/com/example/consistency/integration/FirstLoginRewardDbConcurrencyIT.java), [동시 포인트 차감](../../backend/src/test/java/com/example/consistency/integration/PointSpendDbConcurrencyIT.java).
- RabbitMQ 통합 테스트: [한 번의 API 호출에서 쿠폰 발급 명령 8건을 큐로 보내 3건 발급·5건 거절 확인. 두 인스턴스의 큐 분리는 별도 확인](../../backend/src/test/java/com/example/consistency/integration/MvpLiveInfrastructureIT.java). 로컬 테스트이며 운영 처리량을 비교한 결과는 아니다.

[기존 설계 설명](../portfolio/one-pager.md#control-devices-compared) · [README로 돌아가기](../../README.md#설계-선택과-이유)
