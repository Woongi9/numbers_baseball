# 숫자야구 봇 사용자 지표 — 실측 계획과 쿼리

> 2026-11-07 실측. 로그 원본(`filter-log-events`, 708,791줄)과 prod DB(읽기 전용 SELECT)를 각각 집계하고,
> 6절에서 서로 대조했다. 추정치는 없다. 결과는 5절, 이력서 문구는 8절에 있다.

- **대상 기간**: 2026-07-30 ~ 2026-11-06 KST (11/07은 진행 중이라 제외)
- **작성일**: 2026-11-07
- **코드 기준**: `origin/main` = `develop` = `e47186e`. prod가 이 커밋을 실행 중이라고 가정한다(서버에서 미확인).

---

## 1. 가진 데이터

| 소스 | 있는 것 | 없는 것 |
|---|---|---|
| `game` | `bot_key`, `status`, `tries`, `created_at`, `finished_at`, `game_difficulty` | **유저 FK, 승자**, 추측별 이력, 마지막 활동 시각 |
| `users` | `app_user_id`, `scores` | **생성 시각** |
| `bot_users` | `user_id`, `bot_key`, `bot_user_key`, `score` | **생성 시각** |
| `/baseball/app` 로그 `phase=END` | 이벤트 시각, `botKey`, `botUserKey`, `appUserId`, `command`, `status`, `elapsedMs`, `slow`, `result` | 게임 ID. `result`도 카드 응답이면 빈 값이라 승리 판별 불가 |
| `/baseball/app` 로그 `evt=` | `evt=new_user`(`users` 행 생성), `evt=appuser_migrated` | - |
| `Baseball/Users total` 지표 | 일 1회 `users` 전체 행 수 | 배포 이후 값만 존재. 8/16 시점 datapoint 0개 |
| `pull-metrics.sh` 결과 | 일별·전체 집계 (`scripts/out/`, 8/16 실행분) | 유저별 행. 일자도 UTC `bin(1d)` 기준 |

**결론: 유저 단위 지표의 유일한 소스는 로그다.** DB는 게임·방 단위만 답한다.

`pull-metrics.sh`를 그대로 쓸 수 없는 이유 3가지:

1. 재방문율은 유저별 첫 게임일이 필요한데 Logs Insights 결과는 쿼리당 최대 10,000행이다. 유저가 이미 1만 명을 넘어 잘린다.
2. `count_distinct`는 카디널리티가 높으면 근사값이다(AWS 문서 명시).
3. `bin(1d)`는 UTC다. KST 일자와 9시간 어긋난다.

그래서 원본 이벤트를 받아 로컬에서 정확히 센다.

---

## 2. 지표별 가능 여부

| 지표 | 판정 | 소스 | 비고 |
|---|---|---|---|
| 일별 활성 유저 | 가능 | 로그 | DB 불가: `game`에 유저 없음 |
| 신규 유저 | 가능 | 로그 | DB 불가: 생성 시각 없음 |
| D1 / D7 재방문율 | 가능 | 로그 원본 | DB 불가. Logs Insights 단독도 불가 |
| 1인당 시작 게임 수 | 가능 | 로그 | `START` + `OK` 건수와 `game` 행이 1:1 |
| 1인당 참여 게임 수 | 가능 (복원) | 로그 | 방별 `START` 순서로 게임 경계를 복원. 같은 ms 이벤트의 순서 오차 가능. 출시 전부터 활동한 유저도 기간 내 활동이 있으면 분포에 포함 |
| 완주율, GIVEUP 비율 | 가능 | DB | |
| 명시적 포기 vs 강제 교체 | 가능 (전체 합만) | DB − 로그 | 게임별 구분은 불가 |
| 단체방 vs 1:1 비율 | 가능 | DB, 로그 | `bot_key = bot_user_key`면 1:1 |
| 일별 방 유형 비율 | 가능 | 로그 | `bot_users`에는 시각이 없어 DB는 전 기간 합만 |

| 계산 불가 | 이유 |
|---|---|
| 유저별 승리 수, 유저별 완주율 | `game`에 승자 없음. 로그 `result`는 카드 응답이면 비어 있음. `scores`는 누적 점수라 승수로 환산되지 않음 |
| 유저별 포기 게임 수 (강제 교체 포함) | 강제 교체는 교체 대상 게임의 참여자 기록이 없음 |
| `PLAYING` 게임의 이탈 판정 | 마지막 활동 시각 없음. 방치와 진행 중을 구분 못 함 |
| 방의 실제 인원 | 카카오가 인원을 주지 않음. 봇에 말을 건 사람만 관측됨 |
| 유입 경로, 초대 전환 | 유입 정보를 받지 않음 |
| 실제 사람 수 | 비즈니스 인증 전 `botUserKey` 기준. 엄밀히는 "봇 기준 고유 사용자" |
| 개발자 본인 트래픽 제외 | 테스트 계정을 구분하는 필드 없음. 출시 후 본인 사용은 수치에 포함된다 |

---

## 3. 지표 정의

- **유저 키**: `botUserKey`. `appUserId`는 쓰지 않는다. 인증 전후로 값이 바뀌어 같은 사람이 둘로 갈리기 때문이다.
- **날짜**: 이벤트 시각을 KST로 변환. 11/07 제외.
- **게임 활동**: `command`가 `START` 또는 `GUESS`이고 `status=OK`. 자릿수 오류나 "진행 중 게임 없음"은 제외. 게임이 방 단위라 남이 시작한 게임에 추측만 한 사람도 플레이어로 본다.
- **일별 활성 유저**: 두 가지를 함께 낸다. `DAU(발화)`는 모든 요청, `DAU(게임)`은 게임 활동. 이력서에는 후자가 맞다.
- **신규 유저**: 세 가지를 함께 낸다. 첫 발화 / 첫 게임 활동 / `evt=new_user`(`users` 행 생성). 첫 활동이 출시 전이면 신규에서 뺀다.
- **Dn 재방문율**: 첫 게임일 d0의 유저 중 정확히 d0+n일에 게임 활동이 있는 비율. **d0+n이 11/06을 넘는 유저는 분모에서 뺀다.** "7일 이내 재방문"을 보조로 낸다. "START만" 정의도 함께 내서 정의 민감도를 본다.
- **완주율**: `WON / 기간 내 생성 게임 전체`. 끝난 게임만 분모로 한 값도 같이 낸다. 기간 판정은 `game.created_at`.
- **GIVEUP 비율**: `GIVEUP / 전체`. 단, `GIVEUP`에는 다른 사람의 `시작`으로 강제 교체된 게임이 포함된다(`GameService.startGame`). "사용자가 포기한 비율"로 쓰면 틀린다.
- **1:1 방**: `bot_key = bot_user_key`. `ChatIdentity.from`이 `botGroupKey` 부재 시 `botUserKey`로 폴백한 결과다.

---

## 4. 실행

### 4-1. 준비

```bash
DOC=docs/2026-11-07-product-metrics.md
WORK=$(mktemp -d)   # events.tsv 에 식별자 원문이 담긴다. 저장소 밖에 두고 끝나면 지운다.
sed -n '/^```python$/,/^```$/{/^```/d;p;}' "$DOC" > "$WORK/user_metrics.py"
sed -n '/^```sql$/,/^```$/{/^```/d;p;}' "$DOC" > "$WORK/product_metrics.sql"
python3 "$WORK/user_metrics.py" --self-test   # self-test OK
```

### 4-2. 로그

유효한 AWS 자격 증명이 필요하다. 인출 자체는 `deploy/monitoring/report-agent-iam-policy.json`의 `logs:FilterLogEvents`로 충분하다. 보존 기간 확인에 쓰는 `logs:DescribeLogGroups`는 이 정책에 없으므로, 거부되면 그 명령만 건너뛰고 집계 결과 일별 표의 7/30 행으로 확인한다.

```bash
export AWS_PROFILE=<유효한_프로필>

# 보존 기간 확인: 7/30 로그가 아직 있어야 한다. 비어 있으면(None) 무제한.
aws --region ap-northeast-2 logs describe-log-groups --log-group-name-prefix /baseball/app \
  --query 'logGroups[].[logGroupName,retentionInDays]' --output text

aws --region ap-northeast-2 logs filter-log-events \
  --log-group-name /baseball/app \
  --filter-pattern '?"phase=END" ?"evt=new_user" ?"evt=appuser_migrated"' \
  --query 'events[].[timestamp,message]' --output text > "$WORK/events.tsv"

python3 "$WORK/user_metrics.py" "$WORK/events.tsv" 2026-11-06 > product-metrics-logs.md
```

`product-metrics-logs.md`는 집계값만 담는다.

### 4-3. DB

```bash
ssh -L 13306:<rds-endpoint>:3306 ubuntu@<ec2-host> -N &
mysql -h 127.0.0.1 -P 13306 -u <user> -p --table baseball < "$WORK/product_metrics.sql" > product-metrics-db.txt
```

세션을 `READ ONLY`로 두고 SELECT만 실행한다. 식별자 원문은 출력하지 않는다.

서버 시간대도 확인한다. `created_at`은 JVM의 `LocalDateTime.now()`라 **DB가 아니라 EC2 시간대**를 따른다. `deploy/baseball.service`에 `TZ` 설정이 없고 런북에도 기록이 없다.

```bash
ssh ubuntu@<ec2-host> 'timedatectl | grep "Time zone"'
```

KST가 아니면 SQL의 `DATE(created_at)`과 `@launch`, `@end` 경계를 `created_at + INTERVAL 9 HOUR` 기준으로 고쳐야 한다. 2026-11-07 실행에서는 데이터로 KST임을 확인했다(6절).

### 4-4. 정리

`product-metrics-logs.md`, `product-metrics-db.txt`는 집계값만 담는다. 확인이 끝나면 원본을 지운다.

```bash
rm -rf "$WORK"
```

---

## 5. 결과 (2026-07-30 ~ 2026-11-06 KST, 100일)

### 5-1. 한눈에

| 지표 | 값 | 기준 |
|---|---|---|
| 게임 참여 유저 | **27,705명** | 기간 내 첫 게임 활동. 봇 기준 고유 사용자 |
| 봇 발화 유저 | 29,586명 | 모든 발화 |
| 신규 `users` 행 | 23,643행 | `evt=new_user` |
| 게임 | **75,808판** | 로그·DB 일치 |
| DAU(게임) | 첫 주 평균 1,349 → 최근 28일 평균 **248** | 최고 2,378 (8/03) |
| 신규(첫 게임) | 최근 28일 평균 하루 147명 | |
| D1 재방문율 | **7.0%** (1,936 / 27,582) | |
| D7 재방문율 | **1.6%** (423 / 26,928) | |
| 7일 이내 재방문 | 12.4% (3,348 / 26,928) | |
| 1인당 시작 게임 | 중앙값 1, 평균 3.36 | 1판만 시작한 유저 57.0% |
| 완주율 (WON / 전체) | **52.4%** (39,689 / 75,808) | 끝난 게임 기준 59.9% |
| GIVEUP 비율 | 35.0% | 명시적 포기 16.3% + 강제 교체 18.7% |
| 단체방 비율 | 방의 **99.3%**, 게임의 98.3% | 1:1은 112개 방 |

### 5-2. 일별 활성·신규 (월별 요약)

일별 전체 표는 부록 C에 있다.

| 기간 | 일수 | DAU(게임) 평균 | 중앙값 | 최소~최대 | 신규(첫 게임) 합 |
|---|---|---|---|---|---|
| 7월 30~31일 | 2 | 1,201 | 1,201 | 504~1,898 | 2,339 |
| 8월 | 31 | 558 | 375 | 281~2,378 | 12,850 |
| 9월 | 30 | 321 | 322 | 229~385 | 6,387 |
| 10월 | 31 | 277 | 286 | 143~371 | 5,431 |
| 11월 1~6일 | 6 | 212 | 211 | 181~241 | 698 |

출시 직후 7/31~8/04가 피크였다. 9월에 300명대로 안정됐고 11월 초에는 200명대다. 신규는 최근에도 하루 150명 안팎으로 계속 들어온다. 다만 **DAU의 약 60%가 그날 처음 온 유저**라서, 활성 유저 수는 재방문보다 신규 유입이 받치고 있다.

### 5-3. 재방문율

| 게임 정의 | D1 | D7 | 7일 이내 |
|---|---|---|---|
| START 또는 유효 GUESS | 7.0% (1,936/27,582) | 1.6% (423/26,928) | 12.4% (3,348/26,928) |
| START만 | 6.5% (1,470/22,449) | 1.5% (328/21,940) | 11.7% (2,577/21,940) |

- **정의를 바꿔도 거의 같다.** 수치가 정의 선택 때문에 나온 값이 아니다.
- **주간 코호트도 평평하다.** 첫 주는 D1 7.4%, D7 1.2%이고, 이후 코호트는 D1 5.0~8.4%, D7 0.8~3.1% 범위다. 출시 효과가 걷힌 뒤에도 개선되지 않았다. 표는 부록 C에 있다.
- 마지막 두 코호트(10/29, 11/05)는 관측 기간이 짧아 분모가 작다. 판단에서 뺀다.

**결론: 대부분 한 번 해보고 돌아오지 않는다.** 8명 중 1명이 7일 안에 다시 게임했다.

### 5-4. 1인당 게임 수

| 게임 수 | 시작한 게임 기준 유저 | 비율 | 참여한 게임 기준 유저 | 비율 |
|---|---|---|---|---|
| 1 | 12,846 | 57.0% | 14,505 | 52.4% |
| 2 | 4,398 | 19.5% | 5,772 | 20.8% |
| 3~5 | 3,208 | 14.2% | 4,534 | 16.4% |
| 6~10 | 1,063 | 4.7% | 1,467 | 5.3% |
| 11~30 | 734 | 3.3% | 1,025 | 3.7% |
| 31+ | 291 | 1.3% | 403 | 1.5% |
| 합계 | 22,540 | | 27,706 | |
| 평균 / 중앙값 / p90 | 3.36 / 1 / 5 | | 3.66 / 1 / 6 | |

- **헤비 유저 쏠림:** 31판 이상 시작한 291명(1.3%)이 전체 시작 게임의 29.5%(22,335판)를 만들었다. 상위 1%는 26.6%를 차지한다.
- **최대 762판**이다. 개발자 테스트 계정이 포함됐는지는 구분할 수 없다(2절).
- 합계가 5-1의 고유 유저보다 1명 많다. 출시 전부터 활동한 유저가 포함됐기 때문이다(2절 표 비고).

### 5-5. 게임 결과

| 결과 | 판 | 비율 |
|---|---|---|
| `WON` | 39,689 | **52.4%** |
| `GIVEUP` 합계 | 26,556 | 35.0% |
| ├ 명시적 포기 (`포기` 명령) | 12,380 | 16.3% |
| └ 강제 교체 (남의 `시작`) | 14,176 | 18.7% |
| `PLAYING` (미종료) | 9,563 | 12.6% |
| **합계** | **75,808** | |

- **GIVEUP의 53.4%가 강제 교체다.** 사용자가 고른 포기는 전체 게임의 16.3%뿐이다. 명시적 포기는 로그의 `GIVEUP` + `OK` 건수이고, 강제 교체는 DB `GIVEUP`에서 그 수를 뺀 값이다. 게임별로 나눈 값은 아니다.
- **추측 0회로 끝난 게임이 15,257판(20.1%)이다.** `GIVEUP` 12,639판, `PLAYING` 2,618판. 한 번이라도 추측한 게임으로 좁히면 완주율은 **65.5%**(39,689 / 60,551)가 된다.
- 이긴 게임의 평균 추측 횟수는 11.51회다.

### 5-6. 단체방 vs 1:1

| 방 유형 (`bot_users`, 전 기간) | 방 | 비율 | 참가자 행 |
|---|---|---|---|
| 단체 (참가자 1명) | 9,707 | 59.7% | 9,707 |
| 단체 (참가자 2명 이상) | 6,440 | 39.6% | 15,733 |
| 1:1 | 112 | 0.7% | 112 |

| 기간 내 게임 | 활성 방 | 게임 | 완주율 | GIVEUP 비율 |
|---|---|---|---|---|
| 1:1 | 112 | 1,273 (1.7%) | 56.9% | 38.3% |
| 단체 | 16,098 | 74,535 (98.3%) | 52.3% | 35.0% |

- **사실상 전부 단체방(오픈채팅)이다.**
- 단체방의 60%는 봇과 게임한 사람이 1명뿐이다. 방에 사람이 1명이라는 뜻은 아니다. 실제 인원은 알 수 없다(2절).
- 판정 기준은 `botGroupKey` 유무다. 카카오가 1:1 채팅에도 `botGroupKey`를 보내는 경우가 있다면 1:1이 과소집계된다. 이번 데이터로는 확인할 수 없다.

---

## 6. 대조 결과

| 대조 | 결과 | 판정 |
|---|---|---|
| 로그 일별 `시작 게임` vs SQL 4번 | 합계 75,808 = 75,808. 100일 중 94일 정확 일치. 나머지 6일은 이웃한 이틀이 ±1씩 엇갈린 3쌍(8/21~22, 10/11~12, 10/24~25) | 통과. 자정 직전 게임이 로그 수집 시각 기준으로 다음 날에 찍힌 것 |
| `created_at` 시간대 | `last_game` 17:44가 DB `utc_now` 09:19보다 늦음. DB 세션은 UTC지만 `created_at`은 JVM이 KST로 기록 | 통과. KST로 집계됨 |
| 로그 `신규(users 행)` vs `users_rows` | 23,643 vs 23,718. 차이 75행 | 통과. 출시 전 행 + 11/07 행이고, 둘을 나눌 수는 없음 |
| 게임 시작 유저 ≤ `users` ≤ 게임 활동 유저 | 22,539 ≤ 23,718 ≤ 27,705 | 통과 |
| 방 유형별 게임: 로그 vs SQL 6번 | 1:1 1,273 / 단체 74,535로 일치 | 통과 |
| 1:1 방 존재 | 112개 | 통과 |
| 파싱 실패 | 63 / 708,791 (0.009%) | 무시 가능 |
| `ERROR` | 5건, 모두 `CannotCreateTransactionException` | 7절 참고 |

**검증 범위:** 집계 스크립트와 SQL은 합성 데이터로, 수치는 prod 로그 원본과 prod DB로 서로 대조했다.

---

## 7. 8/16 리포트에서 고칠 부분

[8/16 리포트](2026-08-16-production-metrics-report.md)는 수정하지 않았다. 다음을 고쳐야 한다.

1. **8-1절 "1:1 채팅 62.8%" → 실제 0.7%.** 참가자 1명 방을 1:1로 셌다. 그 방들 대부분은 혼자 플레이된 단체방이다. "혼자 하는 사용자가 더 많았다"는 결론도 틀렸다.
2. **2절 "`users` 행 = 최소 1판 시작한 사람"** → 시작한 사람 + 남의 게임을 맞힌 사람. 이번에 22,539 ≤ 23,718 ≤ 27,705로 확인했다.
3. **7-1절 GIVEUP 해석:** GIVEUP의 53.4%는 강제 교체다. 난이도 판단 근거로 쓰기 어렵다.
4. **"서버 에러 0건"은 8/16까지만 맞다.** 전 기간으로는 707,086건 중 5건이다. 모두 `CannotCreateTransactionException`(DB 연결 실패)이다.
5. **1절 12,662명:** `count_distinct` 근사값일 수 있다. 이번 집계는 기간이 달라 직접 대조하지 못했다.

---

## 8. 이력서 사용

### 쓸 수 있는 문구

> 카카오톡 오픈채팅 숫자야구 봇 개발·운영. 출시 100일간 **게임 참여자 27,705명**,
> **75,808판**, 단체 채팅방 16,098개(전체 게임의 98.3%)

> 게임 완주율 **52.4%**. 한 번 이상 추측한 게임 기준으로는 65.5%

> 출시 3개월 뒤에도 하루 평균 신규 147명, DAU 248명 유지 (최근 28일)

### 쓸 때 주의

- 유저 수는 **"봇 기준 고유 사용자"**다. "회원"이나 "실사용자"로 쓰면 면접에서 반박당한다.
- **재방문율(D1 7.0%, D7 1.6%)은 성과로 쓰기 어렵다.** 쓴다면 문제 발견으로 쓴다. 예: "리텐션 분석으로 1판 후 이탈 57%를 확인하고 개선 과제 도출". 단, 실제로 개선 작업을 했을 때만 쓴다.
- **GIVEUP 35.0%를 이탈률로 쓰지 않는다.** 사용자가 고른 포기는 16.3%다.
- "에러 0건"은 기간을 8/16까지로 명시할 때만 쓴다.
- 기간은 항상 "2026-07-30 ~ 2026-11-06"으로 함께 적는다.

---

## 부록 A. 로그 집계 스크립트

```python
#!/usr/bin/env python3
# 사용: python3 user_metrics.py <events.tsv> [마지막_완전일 YYYY-MM-DD, 기본=KST 어제]
#       python3 user_metrics.py --self-test
import re
import sys
from collections import Counter, defaultdict
from datetime import date, datetime, timedelta, timezone

KST = timezone(timedelta(hours=9))
LAUNCH = date(2026, 7, 30)
END_RE = re.compile(r"phase=END botKey=(\S+) botUserKey=(\S+) appUserId=(\S+) command=(\S+) status=(\S+)")
BUCKETS = [(1, 1), (2, 2), (3, 5), (6, 10), (11, 30), (31, 10**9)]


def pct(a, b):
    return f"{100 * a / b:.1f}%" if b else "-"


def retention(first, active, n, end):
    eligible = [u for u, d in first.items() if d + timedelta(days=n) <= end]
    back = sum(first[u] + timedelta(days=n) in active[u] for u in eligible)
    return back, len(eligible)


def within(first, active, n, end):
    eligible = [u for u, d in first.items() if d + timedelta(days=n) <= end]
    back = sum(any(first[u] < a <= first[u] + timedelta(days=n) for a in active[u]) for u in eligible)
    return back, len(eligible)


def analyze(lines, end):
    events, new_users, migrated, junk = [], Counter(), 0, 0
    for line in lines:
        ts, _, msg = line.partition("\t")
        if "evt=new_user" in msg or "evt=appuser_migrated" in msg:
            day = datetime.fromtimestamp(int(ts) / 1000, KST).date()
            if "evt=new_user" in msg:
                new_users[day] += 1
            else:
                migrated += 1
            continue
        m = END_RE.search(msg)
        if not m or m[2] == "-":
            junk += bool(line.strip())
            continue
        events.append((int(ts), *m.groups()))
    events.sort(key=lambda e: e[0])  # stable: 같은 ms 는 CloudWatch 반환 순서 유지

    first_any, first_play, first_start = {}, {}, {}
    active_play, active_start = defaultdict(set), defaultdict(set)
    day_any, day_play, day_games = defaultdict(set), defaultdict(set), Counter()
    room_game_idx = Counter()
    joined = defaultdict(set)  # user -> {(room, 게임 순번)}
    started = Counter()
    rooms = defaultdict(lambda: {"users": set(), "starts": 0, "dm": False, "played": False})
    statuses, explicit_giveup, real_app_ids = Counter(), 0, set()

    for ts, bot_key, user, app_id, command, status in events:
        day = datetime.fromtimestamp(ts / 1000, KST).date()
        if day > end:
            continue
        ok = status == "OK"
        is_start, is_play = ok and command == "START", ok and command in ("START", "GUESS")
        # 게임 경계는 시작 전 이력까지 포함해 세야 출시 직후 방의 순번이 어긋나지 않는다.
        if is_start:
            room_game_idx[bot_key] += 1
        first_any.setdefault(user, day)
        if is_play:
            first_play.setdefault(user, day)
            active_play[user].add(day)
        if is_start:
            first_start.setdefault(user, day)
            active_start[user].add(day)
        if day < LAUNCH:
            continue
        statuses[status] += 1
        if app_id not in ("-", user):
            real_app_ids.add(user)
        day_any[day].add(user)
        room = rooms[bot_key]
        room["dm"] |= bot_key == user
        if ok and command == "GIVEUP":
            explicit_giveup += 1
        if is_play:
            day_play[day].add(user)
            joined[user].add((bot_key, room_game_idx[bot_key]))
            room["users"].add(user)
            room["played"] = True
        if is_start:
            day_games[day] += 1
            started[user] += 1
            room["starts"] += 1

    in_window = lambda first: {u: d for u, d in first.items() if LAUNCH <= d <= end}
    return dict(
        end=end, junk=junk, parsed=len(events), migrated=migrated, statuses=statuses,
        explicit_giveup=explicit_giveup, real_app_ids=real_app_ids, new_users=new_users,
        day_any=day_any, day_play=day_play, day_games=day_games,
        first_any=in_window(first_any), first_play=in_window(first_play), first_start=in_window(first_start),
        active_play=active_play, active_start=active_start,
        started=started, joined=Counter({u: len(g) for u, g in joined.items()}), rooms=rooms,
    )


def dist_table(title, counter):
    values = sorted(counter.values())
    total = sum(values)
    print(f"\n### {title}\n\n| 게임 수 | 유저 | 비율 | 게임 합 |\n|---|---|---|---|")
    for lo, hi in BUCKETS:
        hit = [v for v in values if lo <= v <= hi]
        label = str(lo) if lo == hi else (f"{lo}+" if hi == 10**9 else f"{lo}-{hi}")
        print(f"| {label} | {len(hit)} | {pct(len(hit), len(values))} | {sum(hit)} |")
    if values:
        top = values[-max(1, len(values) // 100):]
        print(f"\n유저 {len(values)} / 평균 {total / len(values):.2f} / 중앙값 {values[len(values) // 2]}"
              f" / p90 {values[int(len(values) * 0.9)]} / 최대 {values[-1]} / 상위 1% 점유 {pct(sum(top), total)}")


def render(r):
    end = r["end"]
    print(f"## 데이터 품질 (기간 {LAUNCH} ~ {end} KST)\n")
    print(f"- 파싱 {r['parsed']} / 파싱 실패 {r['junk']}")
    print(f"- status: {dict(r['statuses'])}")
    print(f"- 실제 appUserId 수신 유저 {len(r['real_app_ids'])} / evt=appuser_migrated {r['migrated']}")
    print(f"- 고유 유저(정확값): 발화 {len(r['first_any'])} / 게임 활동 {len(r['first_play'])} / 게임 시작 {len(r['first_start'])}")
    print(f"- 명시적 포기(command=GIVEUP, status=OK) {r['explicit_giveup']}")

    print("\n## 일별 활성·신규\n\n| 날짜 | DAU(발화) | DAU(게임) | 신규(첫 발화) | 신규(첫 게임) | 신규(users 행) | 시작 게임 |\n|---|---|---|---|---|---|---|")
    new_any, new_play = Counter(r["first_any"].values()), Counter(r["first_play"].values())
    day = LAUNCH
    while day <= end:
        print(f"| {day} | {len(r['day_any'][day])} | {len(r['day_play'][day])} | {new_any[day]} | {new_play[day]}"
              f" | {r['new_users'][day]} | {r['day_games'][day]} |")
        day += timedelta(days=1)
    print(f"\n합계 신규(users 행) {sum(n for d, n in r['new_users'].items() if LAUNCH <= d <= end)}"
          f" / 시작 게임 {sum(r['day_games'].values())}")

    print("\n## 재방문율\n\n| 게임 정의 | D1 | D7 | 7일 이내 |\n|---|---|---|---|")
    for label, first, active in (("START 또는 유효 GUESS", r["first_play"], r["active_play"]),
                                 ("START만", r["first_start"], r["active_start"])):
        cells = []
        for fn, n in ((retention, 1), (retention, 7), (within, 7)):
            back, total = fn(first, active, n, end)
            cells.append(f"{pct(back, total)} ({back}/{total})")
        print(f"| {label} | {' | '.join(cells)} |")

    print("\n### 주간 코호트 (첫 게임 주, START 또는 유효 GUESS)\n\n| 주 시작일 | 코호트 | D1 | D7 |\n|---|---|---|---|")
    weeks = defaultdict(dict)
    for user, d0 in r["first_play"].items():
        weeks[(d0 - LAUNCH).days // 7][user] = d0
    for week in sorted(weeks):
        d1, t1 = retention(weeks[week], r["active_play"], 1, end)
        d7, t7 = retention(weeks[week], r["active_play"], 7, end)
        print(f"| {LAUNCH + timedelta(weeks=week)} | {len(weeks[week])} | {pct(d1, t1)} ({d1}/{t1}) | {pct(d7, t7)} ({d7}/{t7}) |")

    print("\n## 1인당 게임 수")
    dist_table("시작한 게임", r["started"])
    dist_table("참여한 게임 (로그 복원)", r["joined"])

    played = [x for x in r["rooms"].values() if x["played"]]
    print("\n## 방 유형 (게임 활동 있는 방, 로그 기준)\n\n| 유형 | 방 | 비율 | 게임 활동 유저 | 시작 게임 | 비율 |\n|---|---|---|---|---|---|")
    starts = sum(x["starts"] for x in played)
    for label, group in (("1:1", [x for x in played if x["dm"]]), ("단체", [x for x in played if not x["dm"]])):
        users = set().union(*(x["users"] for x in group)) if group else set()
        n = sum(x["starts"] for x in group)
        print(f"| {label} | {len(group)} | {pct(len(group), len(played))} | {len(users)} | {n} | {pct(n, starts)} |")


def self_test():
    def e(day, hour, room, user, command, status="OK"):
        ts = int(datetime(2026, 8, day, hour, tzinfo=KST).timestamp() * 1000)
        return f"{ts}\tINFO phase=END botKey={room} botUserKey={user} appUserId={user} command={command} status={status} elapsedMs=1 slow=false result=\"\""

    new = int(datetime(2026, 8, 1, 0, tzinfo=KST).timestamp() * 1000)
    r = analyze([
        f"{new}\tINFO evt=new_user traceId=x appUserId=a", "None",
        e(1, 9, "a", "a", "START"), e(1, 10, "a", "a", "GUESS"),           # a: 1:1, 게임 1
        e(2, 9, "a", "a", "START"),                                        # a: D1 재방문, 게임 2
        e(8, 9, "a", "a", "GUESS"),                                        # a: D7 재방문, 게임 2 재참여(중복 아님)
        e(1, 9, "g", "b", "START"), e(1, 10, "g", "c", "GUESS"),           # 단체방: b 시작, c 추측
        e(2, 10, "g", "c", "GUESS", "REJECTED(IllegalStateException)"),    # 무효 추측은 활동 아님
        e(1, 11, "g", "d", "HELP"),                                        # d: 발화만
        e(3, 9, "g", "c", "GIVEUP"),
        e(9, 9, "a", "a", "START"),                                        # end 이후: 전부 무시
    ], date(2026, 8, 8))
    assert r["junk"] == 1 and r["new_users"][date(2026, 8, 1)] == 1
    assert len(r["first_any"]) == 4 and len(r["first_play"]) == 3 and len(r["first_start"]) == 2
    assert retention(r["first_play"], r["active_play"], 1, r["end"]) == (1, 3)
    assert retention(r["first_play"], r["active_play"], 7, r["end"]) == (1, 3)
    assert retention(r["first_start"], r["active_start"], 7, r["end"]) == (0, 2)
    assert within(r["first_play"], r["active_play"], 7, r["end"]) == (1, 3)
    assert r["started"] == {"a": 2, "b": 1} and r["joined"] == {"a": 2, "b": 1, "c": 1}
    assert r["explicit_giveup"] == 1
    assert r["rooms"]["a"]["dm"] and not r["rooms"]["g"]["dm"]
    # D7 은 d0+7 이 관측 범위 밖이면 분모에서 빠져야 한다.
    assert retention({"x": date(2026, 8, 5)}, defaultdict(set), 7, date(2026, 8, 8)) == (0, 0)
    print("self-test OK")


if __name__ == "__main__":
    if sys.argv[1] == "--self-test":
        self_test()
    else:
        last = date.fromisoformat(sys.argv[2]) if len(sys.argv) > 2 else datetime.now(KST).date() - timedelta(days=1)
        with open(sys.argv[1], encoding="utf-8") as f:
            render(analyze(f, last))
```

## 부록 B. DB 쿼리

```sql
-- 읽기 전용. 개인 식별자 원문은 출력하지 않는다. @end 는 미포함 경계(오늘 = 진행 중이라 제외).
SET SESSION TRANSACTION READ ONLY;
SET @launch = '2026-07-30', @end = '2026-11-07';

SELECT '0. 시간대 확인' AS section;
SELECT @@global.time_zone AS global_tz, @@system_time_zone AS system_tz, NOW() AS db_now, UTC_TIMESTAMP() AS utc_now;
SELECT MIN(created_at) AS first_game, MAX(created_at) AS last_game FROM game;

SELECT '1. 전체 규모 (시각 컬럼 없는 테이블은 전 기간)' AS section;
SELECT
  (SELECT COUNT(*) FROM users)                    AS users_rows,
  (SELECT COUNT(*) FROM bot_users)                AS bot_users_rows,
  (SELECT COUNT(DISTINCT bot_key) FROM bot_users) AS rooms,
  (SELECT COUNT(*) FROM game)                     AS games_all,
  (SELECT COUNT(*) FROM game WHERE created_at >= @launch AND created_at < @end) AS games_in_window;

SELECT '2. 게임 결과 (완주율, GIVEUP 비율)' AS section;
SELECT
  COUNT(*)                                                  AS total,
  SUM(status = 'WON')                                       AS won,
  SUM(status = 'GIVEUP')                                    AS giveup,
  SUM(status = 'PLAYING')                                   AS playing,
  ROUND(100 * SUM(status = 'WON') / COUNT(*), 1)            AS won_pct_of_all,
  ROUND(100 * SUM(status = 'GIVEUP') / COUNT(*), 1)         AS giveup_pct_of_all,
  ROUND(100 * SUM(status = 'PLAYING') / COUNT(*), 1)        AS playing_pct_of_all,
  ROUND(100 * SUM(status = 'WON') / NULLIF(SUM(status <> 'PLAYING'), 0), 1) AS won_pct_of_finished
FROM game
WHERE created_at >= @launch AND created_at < @end;

SELECT '3. 추측 0회 게임 분해 (시작만 하고 끝난 게임)' AS section;
SELECT
  status,
  COUNT(*)                                          AS games,
  SUM(tries = 0)                                    AS zero_try_games,
  ROUND(100 * SUM(tries = 0) / COUNT(*), 1)         AS zero_try_pct,
  ROUND(AVG(tries), 2)                              AS avg_tries
FROM game
WHERE created_at >= @launch AND created_at < @end
GROUP BY status
ORDER BY games DESC;

SELECT '4. 일별 게임 (로그 시작 게임과 날짜별 대조)' AS section;
SELECT
  DATE(created_at)                 AS day,
  COUNT(*)                         AS games,
  COUNT(DISTINCT bot_key)          AS active_rooms,
  SUM(status = 'WON')              AS won,
  SUM(status = 'GIVEUP')           AS giveup,
  SUM(status = 'PLAYING')          AS playing
FROM game
WHERE created_at >= @launch AND created_at < @end
GROUP BY DATE(created_at)
ORDER BY day;

-- 1:1 은 ChatIdentity.from 의 폴백 때문에 bot_key = bot_user_key 다. 참가자 1명인 단체방과 구분된다.
SELECT '5. 방 유형 (bot_users 전 기간, 시각 컬럼 없음)' AS section;
SELECT
  CASE WHEN is_dm = 1 THEN '1:1'
       WHEN members = 1 THEN '단체(참가자 1명)'
       ELSE '단체(참가자 2명 이상)' END AS room_type,
  COUNT(*)      AS rooms,
  ROUND(100 * COUNT(*) / (SELECT COUNT(DISTINCT bot_key) FROM bot_users), 1) AS rooms_pct,
  SUM(members)  AS member_rows
FROM (
  SELECT bot_key, COUNT(*) AS members, MAX(bot_key = bot_user_key) AS is_dm
  FROM bot_users
  GROUP BY bot_key
) r
GROUP BY room_type
ORDER BY rooms DESC;

SELECT '6. 방 유형별 게임 (기간 내)' AS section;
SELECT
  CASE WHEN dm.bot_key IS NOT NULL THEN '1:1' ELSE '단체' END AS room_type,
  COUNT(DISTINCT g.bot_key)                    AS active_rooms,
  COUNT(*)                                     AS games,
  SUM(g.status = 'WON')                        AS won,
  ROUND(100 * SUM(g.status = 'WON') / COUNT(*), 1)    AS won_pct,
  ROUND(100 * SUM(g.status = 'GIVEUP') / COUNT(*), 1) AS giveup_pct
FROM game g
LEFT JOIN (SELECT DISTINCT bot_key FROM bot_users WHERE bot_key = bot_user_key) dm
  ON dm.bot_key = g.bot_key
WHERE g.created_at >= @launch AND g.created_at < @end
GROUP BY room_type;
```

## 부록 C. 로그 집계 원본 (일별, 주간 코호트)

`product-metrics-logs.md`(2026-11-07 실행)에서 옮겼다. 일자는 KST다.

| 날짜 | DAU(발화) | DAU(게임) | 신규(첫 발화) | 신규(첫 게임) | 신규(users 행) | 시작 게임 |
|---|---|---|---|---|---|---|
| 2026-07-30 | 537 | 504 | 536 | 503 | 439 | 731 |
| 2026-07-31 | 2016 | 1898 | 1945 | 1836 | 1585 | 3289 |
| 2026-08-01 | 1438 | 1331 | 1289 | 1191 | 1051 | 2286 |
| 2026-08-02 | 1431 | 1325 | 1285 | 1190 | 1026 | 2163 |
| 2026-08-03 | 2538 | 2378 | 2289 | 2160 | 1873 | 3884 |
| 2026-08-04 | 1425 | 1314 | 1099 | 1014 | 893 | 2631 |
| 2026-08-05 | 747 | 690 | 462 | 433 | 382 | 1369 |
| 2026-08-06 | 641 | 598 | 374 | 353 | 297 | 1255 |
| 2026-08-07 | 612 | 561 | 374 | 345 | 290 | 1046 |
| 2026-08-08 | 393 | 351 | 243 | 223 | 186 | 657 |
| 2026-08-09 | 395 | 372 | 281 | 273 | 227 | 656 |
| 2026-08-10 | 488 | 451 | 321 | 300 | 264 | 894 |
| 2026-08-11 | 690 | 642 | 500 | 467 | 390 | 1256 |
| 2026-08-12 | 581 | 543 | 398 | 374 | 317 | 1088 |
| 2026-08-13 | 570 | 528 | 358 | 334 | 293 | 941 |
| 2026-08-14 | 451 | 427 | 272 | 258 | 214 | 850 |
| 2026-08-15 | 320 | 299 | 212 | 201 | 184 | 912 |
| 2026-08-16 | 362 | 340 | 255 | 242 | 213 | 794 |
| 2026-08-17 | 309 | 287 | 208 | 196 | 176 | 711 |
| 2026-08-18 | 443 | 401 | 305 | 281 | 243 | 779 |
| 2026-08-19 | 455 | 426 | 303 | 287 | 241 | 903 |
| 2026-08-20 | 483 | 450 | 323 | 303 | 257 | 877 |
| 2026-08-21 | 407 | 367 | 283 | 255 | 210 | 676 |
| 2026-08-22 | 317 | 294 | 224 | 211 | 182 | 472 |
| 2026-08-23 | 311 | 289 | 224 | 209 | 176 | 490 |
| 2026-08-24 | 361 | 330 | 231 | 214 | 188 | 660 |
| 2026-08-25 | 402 | 375 | 251 | 236 | 201 | 733 |
| 2026-08-26 | 345 | 326 | 234 | 225 | 194 | 592 |
| 2026-08-27 | 396 | 365 | 258 | 240 | 196 | 622 |
| 2026-08-28 | 379 | 359 | 248 | 240 | 196 | 694 |
| 2026-08-29 | 315 | 281 | 217 | 192 | 169 | 392 |
| 2026-08-30 | 323 | 301 | 221 | 211 | 178 | 494 |
| 2026-08-31 | 332 | 307 | 208 | 192 | 156 | 571 |
| 2026-09-01 | 355 | 330 | 243 | 229 | 196 | 518 |
| 2026-09-02 | 298 | 278 | 198 | 191 | 170 | 475 |
| 2026-09-03 | 381 | 347 | 260 | 241 | 218 | 623 |
| 2026-09-04 | 304 | 291 | 199 | 195 | 161 | 423 |
| 2026-09-05 | 269 | 254 | 202 | 198 | 171 | 387 |
| 2026-09-06 | 247 | 229 | 175 | 164 | 139 | 401 |
| 2026-09-07 | 306 | 283 | 186 | 173 | 146 | 475 |
| 2026-09-08 | 395 | 364 | 276 | 254 | 213 | 769 |
| 2026-09-09 | 394 | 370 | 259 | 242 | 201 | 884 |
| 2026-09-10 | 409 | 385 | 267 | 250 | 202 | 770 |
| 2026-09-11 | 344 | 322 | 212 | 202 | 165 | 567 |
| 2026-09-12 | 287 | 262 | 204 | 189 | 164 | 466 |
| 2026-09-13 | 296 | 278 | 198 | 188 | 153 | 525 |
| 2026-09-14 | 306 | 287 | 187 | 176 | 149 | 524 |
| 2026-09-15 | 327 | 314 | 214 | 208 | 171 | 585 |
| 2026-09-16 | 398 | 366 | 252 | 236 | 197 | 843 |
| 2026-09-17 | 360 | 330 | 219 | 205 | 167 | 756 |
| 2026-09-18 | 379 | 354 | 249 | 233 | 191 | 709 |
| 2026-09-19 | 348 | 322 | 243 | 227 | 192 | 730 |
| 2026-09-20 | 278 | 258 | 186 | 174 | 148 | 722 |
| 2026-09-21 | 358 | 337 | 216 | 206 | 173 | 729 |
| 2026-09-22 | 379 | 344 | 234 | 214 | 182 | 729 |
| 2026-09-23 | 386 | 358 | 243 | 225 | 185 | 702 |
| 2026-09-24 | 408 | 373 | 288 | 265 | 219 | 595 |
| 2026-09-25 | 416 | 381 | 304 | 286 | 232 | 718 |
| 2026-09-26 | 343 | 314 | 238 | 220 | 196 | 685 |
| 2026-09-27 | 354 | 318 | 234 | 215 | 191 | 582 |
| 2026-09-28 | 329 | 300 | 189 | 171 | 140 | 581 |
| 2026-09-29 | 329 | 305 | 196 | 180 | 154 | 706 |
| 2026-09-30 | 392 | 365 | 250 | 230 | 192 | 657 |
| 2026-10-01 | 394 | 363 | 246 | 230 | 199 | 714 |
| 2026-10-02 | 358 | 325 | 241 | 221 | 187 | 535 |
| 2026-10-03 | 279 | 259 | 192 | 183 | 161 | 402 |
| 2026-10-04 | 332 | 313 | 258 | 244 | 206 | 413 |
| 2026-10-05 | 298 | 273 | 203 | 189 | 157 | 445 |
| 2026-10-06 | 392 | 371 | 272 | 263 | 206 | 703 |
| 2026-10-07 | 351 | 315 | 233 | 209 | 175 | 581 |
| 2026-10-08 | 370 | 349 | 256 | 244 | 205 | 572 |
| 2026-10-09 | 370 | 340 | 257 | 237 | 198 | 481 |
| 2026-10-10 | 322 | 299 | 226 | 214 | 176 | 437 |
| 2026-10-11 | 323 | 300 | 238 | 225 | 197 | 540 |
| 2026-10-12 | 341 | 311 | 216 | 200 | 172 | 571 |
| 2026-10-13 | 335 | 304 | 196 | 184 | 156 | 536 |
| 2026-10-14 | 332 | 306 | 206 | 190 | 154 | 679 |
| 2026-10-15 | 317 | 300 | 208 | 196 | 169 | 675 |
| 2026-10-16 | 330 | 303 | 211 | 200 | 167 | 680 |
| 2026-10-17 | 300 | 283 | 185 | 175 | 154 | 584 |
| 2026-10-18 | 309 | 284 | 171 | 165 | 139 | 613 |
| 2026-10-19 | 352 | 313 | 214 | 191 | 155 | 611 |
| 2026-10-20 | 231 | 210 | 118 | 111 | 96 | 512 |
| 2026-10-21 | 304 | 286 | 176 | 169 | 145 | 622 |
| 2026-10-22 | 259 | 233 | 143 | 132 | 114 | 625 |
| 2026-10-23 | 279 | 255 | 159 | 144 | 130 | 562 |
| 2026-10-24 | 219 | 201 | 123 | 114 | 101 | 380 |
| 2026-10-25 | 227 | 203 | 133 | 124 | 107 | 395 |
| 2026-10-26 | 253 | 232 | 130 | 122 | 108 | 816 |
| 2026-10-27 | 249 | 230 | 115 | 112 | 88 | 859 |
| 2026-10-28 | 245 | 223 | 140 | 129 | 108 | 483 |
| 2026-10-29 | 244 | 233 | 122 | 118 | 102 | 596 |
| 2026-10-30 | 239 | 223 | 122 | 117 | 105 | 611 |
| 2026-10-31 | 157 | 143 | 83 | 79 | 68 | 225 |
| 2026-11-01 | 196 | 181 | 130 | 121 | 108 | 297 |
| 2026-11-02 | 203 | 192 | 93 | 90 | 75 | 449 |
| 2026-11-03 | 260 | 241 | 149 | 140 | 110 | 531 |
| 2026-11-04 | 237 | 218 | 122 | 112 | 89 | 520 |
| 2026-11-05 | 218 | 203 | 116 | 112 | 92 | 601 |
| 2026-11-06 | 248 | 234 | 131 | 123 | 99 | 748 |

| 주 시작일 | 코호트 | D1 | D7 |
|---|---|---|---|
| 2026-07-30 | 8327 | 7.4% (618/8327) | 1.2% (99/8327) |
| 2026-08-06 | 2335 | 8.0% (187/2335) | 1.7% (40/2335) |
| 2026-08-13 | 1799 | 8.4% (152/1799) | 2.1% (37/1799) |
| 2026-08-20 | 1653 | 5.2% (86/1653) | 1.8% (29/1653) |
| 2026-08-27 | 1495 | 6.3% (94/1495) | 1.3% (19/1495) |
| 2026-09-03 | 1467 | 7.3% (107/1467) | 3.1% (46/1467) |
| 2026-09-10 | 1449 | 6.3% (92/1449) | 1.4% (21/1449) |
| 2026-09-17 | 1484 | 7.1% (105/1484) | 1.9% (28/1484) |
| 2026-09-24 | 1567 | 7.4% (116/1567) | 1.5% (24/1567) |
| 2026-10-01 | 1539 | 5.0% (77/1539) | 0.8% (13/1539) |
| 2026-10-08 | 1494 | 5.7% (85/1494) | 1.9% (28/1494) |
| 2026-10-15 | 1207 | 7.3% (88/1207) | 1.2% (15/1207) |
| 2026-10-22 | 877 | 7.8% (68/877) | 1.6% (14/877) |
| 2026-10-29 | 777 | 6.6% (51/777) | 4.3% (10/235) |
| 2026-11-05 | 235 | 8.9% (10/112) | - (0/0) |
