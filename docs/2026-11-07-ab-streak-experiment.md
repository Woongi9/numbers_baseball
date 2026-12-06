# A/B 실험 제안 — 연속 플레이 표시로 D1 재방문 올리기

> **상태: 진행 중.** 2026-12-04 prod 배포(커밋 `7258c95`)와 함께 시작했다. 판정은 예정일에 한 번만 한다(6절).
> 근거 수치는 [제품 지표](2026-11-07-product-metrics.md)(2026-07-30 ~ 11-06)에서 가져왔다.
>
> | 시작 일시 | 판정 예정일 (28일 + 대기 1일) |
> |---|---|
> | 2026-12-04 16:15 KST (첫 `ab_exposure` 16:15:51) | 2027-01-02 |
>
> 신규 코호트는 2026-12-04 ~ 2026-12-31(KST, 28일)이다. 첫날은 16:15부터라 하루치보다 적다. 분석 때 `START_DAY=2026-12-04`.

---

## 1. 대상 지표: D1 재방문율

| 후보 | 현재 값 | 고르지 않은 이유 |
|---|---|---|
| D7 재방문율 | 1.6% | 가장 낮지만 기준값이 너무 낮다. +50% 효과를 잡는 데도 그룹당 5,134명이 필요하다. 지금 유입 속도로 114일 걸린다 |
| **D1 재방문율** | **7.0%** (START 기준 6.5%) | **선택.** 주간 코호트가 100일 내내 5~8%로 평평하다. 출시 효과가 걷힌 뒤에도 개선되지 않은, 구조적으로 약한 지표다 |
| 1판 후 이탈 | 57.0% | D1의 원인 쪽 지표라 보조 지표로 본다 |
| 완주율 | 52.4% | 약하지 않다 |

D7은 보조 지표로 본다(6절).

---

## 2. 가설

> **게임을 시작할 때 "연속 플레이 N일째"를 보여주면, 내일 다시 올 이유가 생겨 D1 재방문율이 오른다.**

근거:

- **지금은 내일 올 이유가 응답에 하나도 없다.** 점수는 누적되지만 날짜와 무관하다. 시즌 리셋도 9/30부터 꺼져 있다.
- **카카오 스킬은 먼저 메시지를 보낼 수 없다.** 리마인더 푸시가 불가능하니, 다음 방문 동기는 응답 안에서 만들어야 한다.
- **점수 보너스는 쓰지 않는다.** 처리군만 점수를 더 받으면 랭킹과 백분위가 불공정해진다. 같은 방 대조군도 그 랭킹을 본다. 연속 기록은 표시만 바뀌고 점수 체계는 그대로다.

### 처리군에서 바뀌는 것

`시작` 응답 카드 설명 끝에 한 줄을 붙인다. 다른 응답과 점수는 그대로다.

```
새 게임을 시작했습니다. 4자리 숫자를 맞혀보세요. (예: 1234)
🔥 3일 연속 플레이 중! 내일도 '시작'하면 4일째예요.
```

첫날이면 `🔥 오늘 1일째! 내일도 '시작'하면 2일 연속이에요.`

---

## 3. 설계

### 3-1. 그룹 배정

- `SHA-256("streak_v1:" + appUserId)`의 앞 8바이트를 부호 없는 정수로 읽는다. 100으로 나눈 나머지가 50 미만이면 `B`(처리군), 나머지는 `A`.
- **같은 유저는 항상 같은 그룹이다.** 저장소 없이 계산만으로 정해지고, 분석 때 Python `hashlib`로 똑같이 재현된다.
- 실험 이름을 솔트로 넣어, 다음 실험의 배정이 이번 배정과 겹치지 않게 한다.

**주의: 지금 `appUserId`는 `botUserKey` 폴백값이다.** 비즈니스 인증이 끝나 진짜 `appUserId`가 오면 해시가 바뀌고 그룹이 뒤집힐 수 있다. 지금까지 실제 `appUserId` 수신은 0건이다. 실험 중 `evt=appuser_migrated`가 찍힌 유저는 분석에서 뺀다.

### 3-2. 연속 기록 저장

`users`에 컬럼 2개를 추가한다. **두 그룹 모두** 갱신하고, 표시만 처리군에 한다.

| 컬럼 | 타입 | 의미 |
|---|---|---|
| `last_started_on` | `DATE NULL` | 마지막으로 `시작`한 날 (KST) |
| `streak_days` | `INT NOT NULL DEFAULT 0` | 연속 일수 |

- **갱신 시점은 `시작`뿐이다.** `UserService.register`가 이미 `User`를 읽고 있어 추가 SELECT가 없다. 하루 첫 `시작`에서만 UPDATE가 1회 생긴다(더티 체킹).
- 날짜는 `LocalDate.now(ZoneId.of("Asia/Seoul"))`로 계산한다. 서버 시간대에 기대지 않는다.
- **prod 배포 전에 수동 `ALTER TABLE`이 필요하다.** prod는 `ddl-auto: validate`다. MySQL 8의 `ADD COLUMN`은 즉시 반영돼 테이블을 잠그지 않는다.

```sql
ALTER TABLE users
  ADD COLUMN last_started_on DATE NULL,
  ADD COLUMN streak_days INT NOT NULL DEFAULT 0;
```

### 3-3. 이벤트 로그

기존 `evt=new_user`와 같은 형식으로, 같은 요청의 `traceId`와 함께 남긴다. `LogTraceAspect`의 `phase=END` 줄은 건드리지 않는다. `pull-metrics.sh`의 `parse` 패턴이 깨지지 않게 하기 위해서다.

```
evt=ab_exposure   traceId=… exp=streak_v1 group=B appUserId=… botUserKey=… botKey=… streak=3
evt=ab_conversion traceId=… exp=streak_v1 group=B appUserId=… botUserKey=… botKey=… streak=3
```

| 이벤트 | 언제 | 비고 |
|---|---|---|
| `ab_exposure` | 그날 첫 `시작` | **두 그룹 모두** 같은 시점에 남긴다. 대조군은 "보여줄 수 있었던" 시점이다. 분모를 같은 조건으로 맞추기 위해서다 |
| `ab_conversion` | 그날 첫 `시작`이고, 직전 `시작`이 어제 | 어제 노출된 유저가 오늘 돌아왔다는 뜻이다. D1 전환과 정확히 같다 |

신규 유저는 같은 `traceId`의 `evt=new_user`로 가려낸다.

### 3-4. 끄는 스위치

`experiment.streak-v1.enabled` 설정을 둔다. 끄면 표시와 이벤트 로그가 모두 멈춘다. 컬럼 갱신은 계속된다. 재배포 없이 끄려면 환경 변수로 오버라이드하고 서비스만 재시작한다.

---

## 4. 지표

| 구분 | 지표 | 정의 |
|---|---|---|
| **주 지표** | **신규 유저 D1 전환율** | 실험 기간에 첫 `시작`을 한 신규 유저 중, 다음 날 `ab_conversion`이 있는 비율 |
| 보조 | 전체 노출 유저 D1 | 기존 유저 포함. 기준값은 실험 시작 후 대조군 값으로 확인 |
| 보조 | D7 재방문 | 첫 노출 후 7일째 `시작` |
| 보조 | 7일 내 `시작` 일수 | 1인당 평균 |
| 보조 | 1판 후 이탈 | 실험 기간 `시작`이 1회뿐인 유저 비율 |
| 가드레일 | p99 응답시간 | 실험 전과 비교. 악화 금지 |
| 가드레일 | `ERROR` 건수 | 증가 금지 |
| 가드레일 | 1인당 게임 수 | 감소 금지 |

주 지표의 기준값은 **6.5%**다. 제품 지표의 "START만" 정의 D1과 같은 정의이기 때문이다.

---

## 5. 표본 수와 기간

조건: 양측 α = 0.05, 검정력 80%, 기준값 6.5%, 50:50 배정, 두 비율 z-검정.

| 잡고 싶은 효과 (상대) | 처리군 D1 | 그룹당 필요 | 필요 기간 (하루 신규 90명) |
|---|---|---|---|
| +20% | 7.8% | 6,166명 | 137일 |
| +30% | 8.45% | 2,855명 | 64일 |
| **+50%** | **9.75%** | **1,109명** | **25일** |
| +75% | 11.4% | 537명 | 12일 |
| +100% | 13.0% | 326명 | 8일 |

하루 신규 90명의 근거: 최근 7일(10/31~11/06) 첫 게임 유저는 하루 평균 111명이다. 그중 `시작`을 하는 비율은 81%다(22,539 / 27,705).

**제안: 최소 검출 효과(MDE) +50%, 기간 28일 + 판정 대기 1일.**

- 25일을 4주 단위로 올렸다. 요일 효과를 고르게 섞기 위해서다.
- **+50%는 큰 효과다.** 그보다 작은 효과는 이 실험으로 못 잡는다. +30%를 잡으려면 9주 이상 걸린다. 유입이 계속 줄고 있어 그 이상 늘리는 건 권하지 않는다.
- D7 보조 지표까지 보려면 마지막 코호트를 위해 7일을 더 기다린다.

---

## 6. 알려진 위협

| 위협 | 영향 | 대응 |
|---|---|---|
| **단체방 노출 전이** | `시작` 카드는 방 전체에 보인다. 대조군도 처리군의 🔥 줄을 본다 | 효과가 **작게** 측정되는 쪽이다(보수적). 방의 60%는 게임한 사람이 1명뿐이라 전이가 제한적이다. 방 단위 배정은 `appUserId` 배정 요구와 맞지 않아 쓰지 않는다 |
| `appUserId` 개명 | 그룹이 뒤집힘 | `evt=appuser_migrated` 유저 제외 |
| 신기함 효과 | 초반에만 반짝 | 주차별 효과를 따로 본다 |
| 중간 확인 | 유의할 때까지 들여다보면 거짓 양성이 늘어난다 | **판정은 계획된 종료일에 한 번만.** 매일 보는 건 SRM과 가드레일뿐 |
| 표본 비율 불일치 (SRM) | 배정이나 로깅 버그 | 노출 유저 A:B를 카이제곱으로 확인. p < 0.001이면 실험 중단 후 원인 조사 |

---

## 7. 5초 SLO와 p99 확인

추가 비용은 하루 첫 `시작`에서 UPDATE 1회, 해시 계산 1회, 로그 1~2줄이다. `GUESS` 경로는 바뀌지 않는다. 8/16 기준 요청의 81.3%가 `GUESS`다.

구현 시 아래로 확인한다.

1. **쿼리 수 테스트 (CI):** Hibernate `Statistics`로 `시작` 요청의 SQL 수를 센다. 실험을 켜도 첫 `시작`은 UPDATE +1 이하, 같은 날 두 번째 `시작`은 +0이어야 한다. `GUESS`는 +0.
2. **배정 비용 테스트 (CI):** 배정 10만 회의 평균이 50µs 미만. 결정성(같은 입력 → 같은 그룹)과 분포(10만 명 중 B 비율 49~51%)도 함께 확인한다.
3. **부하 테스트 (dev):** `load/skill-play.js`로 실험 배포 전후 p99를 비교한다. 기준은 기존 p99 16ms 대비 +5ms 이내, 5초 초과 0건이다.

`load/skill-play.js`는 시작 발화가 `'숫자야구'`인데, 이 발화는 `START`가 아니라 `HELP`로 분류된다. 그래서 지금 스크립트는 게임 시작 경로를 재지 않는다. 구현 때 `'시작'`으로 고친다.

### 7-1. 검증 결과 (2026-12-04)

| 검증 | 결과 |
|---|---|
| 1. 쿼리 수 (`StreakExperimentIntegrationTest`) | 통과. 그날 첫 `시작` 5개(users UPDATE +1), 같은 날 두 번째 `시작` 4개(+0, 실험 전과 같음), 오답 `GUESS` 2개(+0, users 미접근) |
| 2. 배정 (`StreakExperimentTest`) | 통과. 결정성, Python `hashlib` 재현값 4건 일치, 10만 명 중 B 49~51%, 평균 약 2µs |
| 3. 부하 (dev, `load/skill-play.js` 15 VU 4분) | 아래 표. 5초 초과 서버 0건 |

dev 부하 테스트는 실험 전(HEAD) jar와 실험 jar를 번갈아 두 번씩 배포해 같은 조건(배포 직후 콜드 JVM)으로 쟀다. 서버 `phase=END`의 `elapsedMs` 기준이다.

| 회차 | 전체 p99 | `START` p99 | `GUESS` p99 | 서버 최대 | 5초 초과 |
|---|---|---|---|---|---|
| 실험 전 1 | 54ms | 59ms | 40ms | 295ms | 0 |
| 실험 1 | 63ms | 70ms | 46ms | 278ms | 0 |
| 실험 전 2 | 64ms | 66ms | 54ms | 367ms | 0 |
| 실험 2 | 51ms | 50ms | 34ms | 349ms | 0 |
| **평균 차이 (실험 − 전)** | **−2ms** | **−2.5ms** | | | |

- 회차 간 흔들림이 ±10ms다. 코드가 바뀌지 않은 `GUESS`도 그만큼 움직인다. 평균으로는 +5ms 기준을 넘지 않는다.
- 16ms 기준값은 prod 값이다. dev는 `show-sql: true`이고 배포 직후 콜드 상태라 절대값이 더 높다. 비교는 dev 안에서만 한다.
- 클라이언트(k6) p99는 1.2~1.9s로 대부분 Cloudflare 구간 시간이다. 실험 2에서 클라이언트 쪽 5초 초과 1건(5.63s), 실험 전 2에서 요청 실패 0.81%가 있었는데 둘 다 서버 로그에 도달 기록이 없다(서버 최대 349ms). 네트워크 구간 문제로 보고 실험과 무관하게 판단했다.
- dev 스키마는 `ddl-auto: update`가 `add column last_started_on date`, `add column streak_days integer not null`로 추가했다. prod `ALTER`와 타입이 같아 `validate`를 통과한다.

---

## 8. 결과 해석 기준 (사전 등록)

실험 전에 정해 두고, 결과를 본 뒤 바꾸지 않는다.

**판정 절차**

1. SRM 확인. 실패하면 결과를 버린다.
2. 가드레일 확인. 하나라도 나빠졌으면 효과와 상관없이 처리안을 출시하지 않는다.
3. 주 지표로 두 비율 z-검정. 차이(B − A)와 95% 신뢰구간을 보고한다.

**결과별 결정**

| 결과 | 결정 |
|---|---|
| p < 0.05, 차이 > 0 | 처리안 전원 적용 |
| p < 0.05, 차이 < 0 | 처리안 폐기 |
| 유의하지 않음, 신뢰구간 상단 < +3.25%p (MDE) | **"있어도 MDE보다 작은 효과"로 판단.** 유지 비용(컬럼 2개, 코드 1곳)이 작으니 보조 지표가 모두 같은 방향이면 적용, 아니면 폐기 |
| 유의하지 않음, 신뢰구간이 0과 MDE를 모두 포함 | **판단 불가.** 기간 연장은 한 번만 하고, 다시 계산한 표본 수까지만 늘린다. 그래도 불가면 폐기 |

**하지 않는 것**

- 보조 지표 중 유의한 것만 골라 성공이라 부르기
- 유의할 때까지 기간 늘리기
- 분석 대상(신규 / 전체)을 결과를 보고 바꾸기

---

## 9. 구현 범위 (승인 후)

| 파일 | 변경 |
|---|---|
| `domain/user/User.kt` | 컬럼 2개 + 연속 기록 갱신 메서드 |
| `service/UserService.kt` | `register`에서 갱신, 이벤트 로그 |
| 신규 `service/Experiment.kt` | 해시 배정 순수 함수 |
| `service/GameService.kt` | `StartOutcome`에 streak, group 전달 |
| `controller/SkillController.kt` | 처리군 `시작` 카드에 한 줄 추가 |
| `application-prod.yml`, `application-dev.yml` | 스위치 |
| 테스트 | 배정 단위 테스트, 쿼리 수 통합 테스트, 표시 분기 테스트 |
| `load/skill-play.js` | 시작 발화 수정 |
| 이 문서 | 분석 쿼리 추가, 결과 기록 |

**배포 순서:** dev `ALTER` → dev 배포 → 부하 테스트 → prod `ALTER` → prod 배포 → 실험 시작일 기록.

---

## 10. 승인된 결정

1. **가설:** 연속 플레이 표시로 진행한다.
2. **MDE와 기간:** +50%, 28일 + 판정 대기 1일.
3. **스키마 변경:** `users` 컬럼 2개 추가. prod `ALTER`는 운영자가 직접 실행한다.
4. **이벤트 로그:** `appUserId`, `botUserKey`, `botKey`를 원문으로 남긴다. `phase=END` 줄과 같은 수준이다.

---

## 11. 분석 쿼리

판정일에 한 번 돌린다(6절 "중간 확인"). SRM과 가드레일은 매일 돌려도 된다.

### 11-1. 로그 내보내기

Logs Insights는 결과가 1만 행에서 잘린다. 유저 단위로 이어 붙여야 하니 `filter-log-events`로 전부 받는다(CLI가 페이지를 자동으로 넘긴다). 시각은 KST 기준 에포크 밀리초다.

```bash
export AWS_PROFILE=<프로필> REGION=ap-northeast-2 LOG_GROUP=/baseball/app
START_DAY=2026-12-XX                     # 실험 시작일 (KST)
S=$(date -j -f "%Y-%m-%d %H:%M:%S %z" "$START_DAY 00:00:00 +0900" +%s)000
E=$(( S / 1000 + 29 * 86400 ))000        # 28일 + 판정 대기 1일

aws --region $REGION logs filter-log-events --log-group-name $LOG_GROUP --start-time $S --end-time $E \
  --filter-pattern '?"evt=new_user" ?"evt=ab_exposure" ?"evt=ab_conversion" ?"evt=appuser_migrated"' \
  --query 'events[].message' --output json > events.json

aws --region $REGION logs filter-log-events --log-group-name $LOG_GROUP --start-time $S --end-time $E \
  --filter-pattern '"phase=END" "command=START"' \
  --query 'events[].message' --output json > starts.json

python3 streak_v1.py events.json starts.json $START_DAY 28
```

### 11-2. 분석 스크립트 (`streak_v1.py`)

신규 유저 D1 전환율(주 지표), SRM 카이제곱, 1인당 게임 수 가드레일을 계산한다. 표준 라이브러리만 쓴다.

- **신규 유저:** `ab_exposure`와 같은 `traceId`에 `evt=new_user`가 있는 유저. 첫 노출일(day0)이 `[시작일, 시작일+28일)` 안이어야 한다.
- **전환:** 같은 `appUserId`의 `ab_conversion`이 day0+1에 있다.
- **제외:** `evt=appuser_migrated`의 `from`/`to`에 나온 유저(3-1).
- **SRM:** 자유도 1 카이제곱. p < 0.001이면 실패.
- **z-검정:** p-value는 합동 비율, 95% 신뢰구간은 비합동 표준오차로 계산한다.

```python
import hashlib, json, math, re, sys
from collections import defaultdict
from datetime import date, timedelta

events_file, starts_file, start_day, days = sys.argv[1], sys.argv[2], date.fromisoformat(sys.argv[3]), int(sys.argv[4])
end_day = start_day + timedelta(days=days)          # 신규 코호트는 [start_day, end_day)
kv = lambda m: dict(re.findall(r'(\w+)=(\S+)', m))
day = lambda m: date.fromisoformat(m[:10])          # 로그 줄 맨 앞 타임스탬프가 KST

def group(app_user_id):
    h = hashlib.sha256(f"streak_v1:{app_user_id}".encode()).digest()
    return "B" if int.from_bytes(h[:8], "big") % 100 < 50 else "A"

new_traces, migrated, exposures, conversions = set(), set(), [], set()
for m in json.load(open(events_file)):
    f = kv(m)
    if f.get("evt") == "new_user": new_traces.add(f["traceId"])
    elif f.get("evt") == "appuser_migrated": migrated |= {f["from"], f["to"]}
    elif f.get("evt") == "ab_exposure": exposures.append((day(m), f))
    elif f.get("evt") == "ab_conversion": conversions.add((f["appUserId"], day(m)))

# 1) SRM — 기간 중 노출된 전체 유저
exposed = {f["appUserId"]: f["group"] for d, f in exposures
           if start_day <= d < end_day and f["appUserId"] not in migrated}
def srm(counts):
    a, b = counts.get("A", 0), counts.get("B", 0)
    e = (a + b) / 2
    chi2 = ((a - e) ** 2 + (b - e) ** 2) / e if e else 0.0
    return a, b, chi2, math.erfc(math.sqrt(chi2 / 2))   # 자유도 1 카이제곱 p-value
cnt = defaultdict(int)
for g in exposed.values(): cnt[g] += 1
a, b, chi2, p = srm(cnt)
print(f"[SRM 전체 노출] A={a} B={b} chi2={chi2:.2f} p={p:.4g} {'실패: 중단 후 원인 조사' if p < 0.001 else 'OK'}")

# 2) 주 지표 — 신규 유저 D1 전환율
cohort = {}
for d, f in exposures:
    if f["traceId"] in new_traces and start_day <= d < end_day and f["appUserId"] not in migrated:
        cohort.setdefault(f["appUserId"], (f["group"], d))
n, x = defaultdict(int), defaultdict(int)
for uid, (g, d0) in cohort.items():
    n[g] += 1
    x[g] += (uid, d0 + timedelta(days=1)) in conversions
a, b, chi2, p = srm(n)
print(f"[SRM 신규 코호트] A={a} B={b} chi2={chi2:.2f} p={p:.4g} {'실패' if p < 0.001 else 'OK'}")
pa, pb = (x["A"] / n["A"] if n["A"] else 0), (x["B"] / n["B"] if n["B"] else 0)
print(f"[주 지표] A={x['A']}/{n['A']}={pa:.2%} B={x['B']}/{n['B']}={pb:.2%}")
if n["A"] and n["B"]:
    pool = (x["A"] + x["B"]) / (n["A"] + n["B"])
    se0 = math.sqrt(pool * (1 - pool) * (1 / n["A"] + 1 / n["B"]))
    z = (pb - pa) / se0 if se0 else 0.0
    se = math.sqrt(pa * (1 - pa) / n["A"] + pb * (1 - pb) / n["B"])
    print(f"  차이(B-A)={pb - pa:+.2%}p  95% CI=[{pb - pa - 1.96 * se:+.2%}p, {pb - pa + 1.96 * se:+.2%}p]  "
          f"z={z:.2f}  p={math.erfc(abs(z) / math.sqrt(2)):.4g}")

# 3) 가드레일 — 1인당 게임 수(START 요청 수 / 시작한 유저 수), 그룹은 해시로 재계산
games = defaultdict(int)
for m in json.load(open(starts_file)):
    if start_day <= day(m) < end_day:
        uid = kv(m)["appUserId"]
        if uid not in migrated: games[uid] += 1
per = defaultdict(list)
for uid, c in games.items(): per[group(uid)].append(c)
for g in "AB":
    v = per[g]
    print(f"[가드레일 1인당 게임 수] {g}: {sum(v) / len(v) if v else 0:.2f} (유저 {len(v)})")
```

### 11-3. 가드레일: p99와 `ERROR` (Logs Insights)

두 그룹이 같은 서버를 쓰므로 그룹 비교가 아니라 **실험 기간 vs 직전 28일**로 본다. 같은 쿼리를 두 기간에 한 번씩 돌린다. 파싱은 `pull-metrics.sh`의 `PARSE`와 같다.

```
filter @message like /phase=END/
| parse @message "botKey=* botUserKey=* appUserId=* command=* status=* elapsedMs=* slow=* result=" as botKey, botUserKey, appUserId, command, status, elapsedMs, slow
| fields elapsedMs * 1 as ms
| stats count(*) as reqs, pct(ms, 99) as p99, max(ms) as max_ms by status
```

- **p99:** `status=OK` 행의 `p99`. 직전 28일보다 나빠지면 안 된다.
- **`ERROR`:** `status=ERROR` 행의 `reqs`. `error_count` 지표 필터(`"status=ERROR"`)와 같은 기준이다. 늘면 안 된다.

검증 범위: 스크립트는 dev 로그(2026-12-04 부하 테스트)와 합성 데이터(전환 1건, 개명 유저 제외 1건)로 확인했다. `filter-log-events` 명령과 Logs Insights 쿼리는 작성 환경에서 AWS에 접속할 수 없어 실행해 보지 못했다. 첫 SRM 확인 때 함께 확인한다.
