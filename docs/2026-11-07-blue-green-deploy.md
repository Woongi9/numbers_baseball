# Blue-Green 무중단 배포 — 측정 절차와 설계 제안

> **상태: before(dev)와 after(로컬, Docker) 측정 완료. dev·prod 적용 전.** 6절 참고. 4절의 systemd 설계는 Docker 컨테이너 방식으로 바뀌었다.
> 2절 절차로 dev의 현재 다운타임을 재고, 3절 메모리 확인 결과와 함께 4-9의 결정에 답하면 구현한다.
> 구현 뒤 같은 절차로 다시 재서 6절에 before/after를 남긴다.

---

## 1. 현재 배포와 예상 다운타임

`deploy.yml`과 `deploy-dev.yml`은 같은 순서로 배포한다.

```
stop.sh (systemctl stop)  →  sleep 5  →  start.sh (jar 교체 → systemctl start → 헬스체크 최대 30초)
```

- **서비스는 `stop` 순간부터 앱이 다시 요청을 받을 때까지 내려가 있다.** 그동안 nginx는 `502`를 돌려준다.
- 예상 다운타임은 5초 + Spring 기동 시간이다. 기동 시간은 실측 전이라 모른다.
- **헬스체크가 실패하면 롤백하면서 한 번 더 재시작한다.** 다운타임이 그만큼 더 길어진다.
- 카카오는 실패한 요청을 다시 보내지 않는다. 배포 중 들어온 발화는 사용자에게 "응답 없음"으로 보인다.

---

## 2. 다운타임 측정 절차 (dev, 9090)

### 2-1. 방법

`load/deploy-downtime.js`가 초당 10건의 요청을 일정하게 보낸다. 200이 아니거나 5초 안에 응답이 없는 요청만 `보낸시각(ms) 상태코드 에러코드`로 기록한다.

- **요청은 `게임 규칙`(HELP)이다.** DB를 건드리지 않아 dev 데이터를 더럽히지 않는다.
- **공개 도메인(Cloudflare → nginx → 앱)으로 보낸다.** 카카오가 보는 경로와 같다. 무중단 전환도 nginx에서 일어나므로 nginx를 건너뛰면 재는 의미가 없다.
- **배포는 같은 jar로 다시 한다.** 워크플로와 같은 `stop-dev.sh → sleep 5 → start-dev.sh`를 실행하되 코드는 바뀌지 않는다.
- **중단 시간은 실패가 이어진 구간의 길이다.** 첫 실패부터 마지막 실패까지에 요청 간격 0.1초를 더한다. 실패 사이에 1초 넘게 성공하면 다른 구간으로 나눈다.

로컬 가짜 서버로 검증했다. 2초, 1초를 내렸을 때 `중단 2.1s, 실패 21건` / `중단 1.1s, 실패 11건`으로 나왔다.

### 2-2. 실행

**창 A**

```bash
cd /Users/eomjin-ung/study/project/numbers_baseball
OUT=$(mktemp -d); echo "$OUT"

# 0) 기준선: 배포 없이 1분. 실패가 0건이어야 본측정을 믿을 수 있다(Cloudflare 구간 잡음 확인).
DURATION=1m k6 run --log-format=raw --log-output=file="$OUT/baseline.log" load/deploy-downtime.js

# 1) 본측정: 3분 동안 요청을 흘린다. 시작 후 30초쯤 창 B를 실행한다.
DURATION=3m k6 run --log-format=raw --log-output=file="$OUT/run1.log" load/deploy-downtime.js \
  | tee "$OUT/run1-summary.txt"
```

**창 B** (창 A 시작 30초 뒤)

```bash
ssh numbers-baseball '
  echo "deploy start $(date +%T.%N)"
  cp ~/baseball-dev.jar ~/deploy/baseball-dev.jar &&
  ~/scripts/stop-dev.sh && sleep 5 && ~/scripts/start-dev.sh
  rc=$?
  echo "deploy end   $(date +%T.%N) exit=$rc"
'
```

**집계** (창 A, k6가 끝난 뒤)

```bash
downtime() {
  grep -E '^[0-9]{13} ' "$1" | sort -n | awk '
    NR==1 { s=$1; p=$1; n=0 }
    { if ($1 - p > 1000) { printf "중단 %.1fs, 실패 %d건\n", (p-s)/1000+0.1, n; s=$1; n=0 } p=$1; n++ }
    END { if (NR) printf "중단 %.1fs, 실패 %d건\n", (p-s)/1000+0.1, n; else print "실패 0건" }'
}
downtime "$OUT/baseline.log"
downtime "$OUT/run1.log"
grep -E 'http_reqs|http_req_failed' "$OUT/run1-summary.txt"
```

1)~집계를 `run2`, `run3`으로 바꿔 **3회** 반복한다. 기동 시간은 매번 조금씩 다르다. 세 결과와 `deploy start/end` 시각을 6절에 옮긴다.

`grep`으로 숫자 줄만 고르는 이유가 있다. k6가 자체 경고(`Request Failed`)도 같은 로그 파일에 쓰기 때문이다.

---

## 3. 설계 전 확인: 메모리

**Blue-Green은 잠시 JVM 2개를 같이 띄운다. 지금 서버에 그 여유가 있는지가 설계의 첫 관문이다.**

| | 힙 설정 | 비고 |
|---|---|---|
| prod | `-Xms512m -Xmx1g` | 시작부터 힙 512MB를 잡는다 |
| dev | `-Xms128m -Xmx384m` | |
| 인스턴스 | t4g.small, 2GB | 메모리 알람 85% |

prod 배포 중에는 prod JVM 2개 + dev JVM 1개가 같이 뜬다. **`-Xms512m` 그대로면 힙 최소치만 1.1GB다.** 메타스페이스·스레드·OS·nginx·CloudWatch Agent를 더하면 2GB를 넘어 OOM killer가 기존 prod를 죽일 수 있다. 실제 사용량은 재봐야 안다.

```bash
ssh numbers-baseball 'free -m; echo; ps -o rss=,args= -C java | cut -c1-100; echo; df -h /; swapon --show'
```

이 출력을 주면 4-6의 대응을 확정한다. 출력에 비밀값은 없다.

---

## 4. 설계 제안

### 4-1. 구조

```
                         ┌─ 127.0.0.1:8080  baseball@8080 (blue)
Cloudflare → nginx:443 ──┤        ↑ upstream 파일 한 줄로 전환
                         └─ 127.0.0.1:8081  baseball@8081 (green)

dev 는 9090 / 9091 로 같은 구조.
```

| | 지금 | 바뀐 뒤 |
|---|---|---|
| prod 포트 | 8080 | 8080 / 8081 번갈아 |
| dev 포트 | 9090 | 9090 / 9091 번갈아 |
| systemd | `baseball.service` | `baseball@.service` 템플릿, 인스턴스 이름 = 포트 |
| jar | `baseball.jar` + `.bak` | `app/baseball-8080.jar`, `app/baseball-8081.jar` (직전 버전이 남아 롤백 원본이 됨) |
| nginx | `proxy_pass http://localhost:8080` | `proxy_pass http://baseball_prod` + upstream 파일 |
| 배포 스크립트 | `stop.sh`, `start.sh` (+ dev 2개) | `deploy-bg.sh <prod\|dev>` 1개 |

보안 그룹은 그대로다. 새 포트는 `127.0.0.1`에서만 쓴다.

### 4-2. 배포 순서 (`deploy-bg.sh prod`)

1. **잠금:** `flock`으로 호스트 단위 배포 잠금을 잡는다. prod와 dev 워크플로는 서로 취소하지 않으므로, 동시에 돌면 JVM 4개가 뜬다(4-6).
2. **활성 색 판별:** upstream 파일의 포트를 읽는다. 반대쪽이 대기 색이다.
3. **jar 배치:** 스테이징 jar를 `app/baseball-<대기>.jar`로 옮긴다.
4. **대기 색 기동:** `systemctl restart baseball@<대기>`.
5. **직접 헬스체크:** `127.0.0.1:<대기>/actuator/health`가 60초 안에 `UP`이어야 한다. DB 헬스 포함이다. **실패하면 대기 색을 멈추고 종료한다.** 트래픽은 한 번도 넘어가지 않았으니 사용자 영향은 없다.
6. **전환:** upstream 파일을 대기 포트로 바꾸고 `nginx -t` 후 `systemctl reload nginx`. reload는 기존 연결을 끊지 않는다. 옛 워커가 처리 중인 요청을 끝내고 내려간다.
7. **nginx 경유 확인:** `curl --resolve numbers-baseball.com:443:127.0.0.1 https://numbers-baseball.com/actuator/health`. **실패하면 upstream을 원래대로 돌리고 대기 색을 멈춘다.** 옛 버전은 아직 떠 있다.
8. **옛 버전 종료:** 5초 기다린 뒤 `systemctl stop baseball@<활성>`. graceful shutdown(4-3)이 처리 중인 요청을 마치고 내려간다.
9. **이미지 프리워밍:** 기존 `start.sh` 7단계를 옮긴다. prod만 해당.

### 4-3. 처리 중 요청 보호

```yaml
# application-prod.yml, application-dev.yml
server:
  shutdown: graceful
spring:
  lifecycle:
    timeout-per-shutdown-phase: 20s
```

systemd 유닛에는 `TimeoutStopSec=30`을 둔다. Spring의 20초보다 길어야 systemd가 먼저 `SIGKILL`을 보내지 않는다.

**전환과 종료 사이 5초는 nginx reload용이다.** 옛 nginx 워커가 옛 포트로 보낸 마지막 요청이 끝날 시간이다. 우리 요청은 p99가 16ms라 5초면 충분하다.

### 4-4. 롤백

| 상황 | 동작 | 사용자 영향 |
|---|---|---|
| 새 버전 기동·헬스체크 실패 | 자동. 대기 색 정지, 전환 안 함 | 없음 |
| 전환 직후 nginx 경유 확인 실패 | 자동. upstream 원복 (옛 버전 아직 실행 중) | 수 초 이내 |
| 배포 후 버그 발견 | 수동. `deploy-bg.sh prod rollback` | 없음 (같은 무중단 절차) |

수동 롤백은 직전 색의 jar가 디스크에 남아 있어서 가능하다. 그 jar로 직전 색을 띄우고 4-2의 4~8단계를 그대로 밟는다. 빌드나 업로드가 필요 없다.

### 4-5. 로그

두 JVM이 같은 `server.log`에 쓰면 안 된다. logback이 파일을 굴릴 때(rollover) 두 프로세스가 같은 파일을 건드리면 로그가 깨진다.

- 유닛 인자로 `--logging.file.name=/home/ubuntu/logs/server-%i.log`를 넘긴다.
- `amazon-cloudwatch-agent.json`에 두 파일을 따로 적는다. 와일드카드를 쓰면 에이전트가 가장 최근 파일 하나만 따라가므로 쓰지 않는다. 로그 그룹은 `/baseball/app` 그대로이고 스트림만 `{instance_id}-8080` / `{instance_id}-8081`로 나뉜다.
- 로그 그룹 단위로 조회하는 metric filter, `pull-metrics.sh`, 제품 지표 스크립트는 바꿀 필요가 없다.
- 에이전트 설정은 서버에서 한 번 다시 적용해야 한다.

### 4-6. 메모리 대응 (3절 결과로 확정)

| 방안 | 비용 | 효과 |
|---|---|---|
| prod `-Xms512m` → `-Xms256m` | 없음 | 겹치는 동안 최소 점유가 줄어든다. 힙은 필요하면 `-Xmx1g`까지 늘어난다 |
| 스왑 1GB (EBS 루트 볼륨 안) | 없음. 디스크 여유만 쓴다 | 겹치는 수십 초 동안 OOM 대신 스왑으로 버틴다. 평상시에는 쓰이지 않는다 |
| 배포 잠금 (4-2 1단계) | 없음 | prod와 dev가 동시에 배포돼 JVM 4개가 뜨는 경우를 막는다 |

**추천: 셋 다 적용.** 3절 수치가 넉넉하면 스왑은 뺀다.

### 4-7. 겹치는 동안의 부작용

- **스케줄러:** `UserMetricPublisher`(매일 00:05)가 두 JVM에서 모두 돌 수 있다. 겹침은 수십 초이고, 값이 같은 유저 수라 중복돼도 무해하다. `SeasonReset`은 꺼져 있다.
- **DB 커넥션:** HikariCP 풀 10개 × 2. 겹치는 동안만 20개이고 RDS `db.t4g.micro` 한도보다 한참 낮다.
- **스키마:** 새 버전과 옛 버전이 잠시 같은 DB를 쓴다. 컬럼을 지우거나 이름을 바꾸는 배포는 두 단계로 나눠야 한다(추가 → 배포 → 정리). 지금 prod는 `ddl-auto: validate`라 이 원칙만 런북에 적는다.

### 4-8. 바꾸는 파일

| 파일 | 변경 |
|---|---|
| `deploy/scripts/deploy-bg.sh` | 신규. prod/dev 공용, 배포와 `rollback` |
| `deploy/scripts/start*.sh`, `stop*.sh` | 삭제 |
| `deploy/baseball@.service`, `deploy/baseball-dev@.service` | 신규 템플릿. 기존 유닛 대체 |
| `deploy/nginx-baseball.conf` | upstream 방식으로 |
| `deploy/amazon-cloudwatch-agent.json` | 로그 파일 2개 |
| `application-prod.yml`, `application-dev.yml` | graceful shutdown |
| `.github/workflows/deploy.yml`, `deploy-dev.yml` | 3단계를 `deploy-bg.sh` 호출로 |
| `DEPLOY_RUNBOOK.md` | 최초 전환 절차, sudoers, 롤백, 스키마 변경 원칙 |
| 이 문서 | after 측정 결과 |

`deploy-bg.sh`는 서버 없이 검증할 수 없는 부분이 많다. 로컬에서는 `bash -n`과 shellcheck만 돌린다. 실제 검증은 dev 배포와 2절 측정으로 한다.

**최초 전환도 무중단으로 할 수 있다.** 지금 8080에서 도는 `baseball.service`를 활성 색으로 보고 8081에 새 버전을 띄워 넘어간 뒤, 옛 유닛을 `stop` + `disable` 한다. 이 수동 단계는 런북에 적는다. dev로 먼저 한 번 해본다.

### 4-9. 승인이 필요한 결정

1. **포트:** prod 8080/8081, dev 9090/9091을 써도 되는가?
2. **메모리:** 4-6 세 가지 적용. 3절 측정 후 확정한다.
3. **sudoers:** `baseball@*`, `baseball-dev@*` 유닛의 start/stop/restart와 `nginx -t`, `systemctl reload nginx`를 NOPASSWD로 추가해도 되는가? upstream 파일은 ubuntu 소유로 `/etc/nginx/baseball/`에 두어 sudo 없이 쓴다. 그러면 ubuntu 계정이 nginx 설정 일부를 바꿀 수 있게 된다.
4. **로그 분리:** 4-5대로 파일과 스트림을 나누고 에이전트를 재적용해도 되는가?

---

## 5. 목표

| 지표 | 목표 |
|---|---|
| 배포 중 실패 요청 | 0건 |
| 중단 시간 | 0초 |
| 배포 소요 시간 | 지금과 비슷하게 (기동 시간이 전체의 대부분) |
| 기준선 대비 p99 | 배포 구간에서도 5초 초과 0건 |

---

## 6. 결과 (2026-12-11)

측정 도구는 2절 그대로다(초당 10건, `게임 규칙`, 5초 초과·비200을 실패로 집계). 배포는 5회씩 했다.

- **before:** dev(`dev.numbers-baseball.com`, Cloudflare 경유), `stop-dev.sh → sleep 5 → start-dev.sh`, 같은 jar 재배포.
- **after:** **로컬**(Docker Desktop, arm64)에서 `deploy/docker/deploy-bg.sh`. nginx 1.24 컨테이너 + MySQL 8.4.8 컨테이너. dev 서버에는 아직 적용하지 않았다(3절 메모리 문제, 아래).
- 설계는 4절의 systemd 방식이 아니라 **Docker 컨테이너 2개(blue/green)** 로 바꿨다. 흐름(기동 → 직접 헬스체크 → upstream 전환 → nginx 경유 확인 → 옛 색 종료)은 4-2와 같다.

| | 회차 | 실패 요청 | 중단 시간 | 전체 요청 | 배포 소요 |
|---|---|---|---|---|---|
| 기준선 dev (배포 없음, 1분) | 1 | 0 | 0 | 601 | |
| 기준선 로컬 (배포 없음, 1분) | 1 | 0 | 0 | 600 | |
| **before** dev | 1 | 207 | 20.7s | 1200 | 24.09s |
| | 2 | 200 | 20.0s | 1200 | 21.08s |
| | 3 | 200 | 20.0s | 1200 | 21.06s |
| | 4 | 198 | 19.8s | 1201 | 21.06s |
| | 5 | 196 | 19.6s | 1201 | 20.95s |
| **after** 로컬 | 1 | 0 | 0 | 901 | 11.27s |
| | 2 | 0 | 0 | 901 | 10.20s |
| | 3 | 0 | 0 | 901 | 12.36s |
| | 4 | 0 | 0 | 901 | 10.21s |
| | 5 | 0 | 0 | 900 | 10.68s |

로컬 실패 경로 확인: 헬스체크 실패 이미지, 없는 이미지, 전환 후 nginx 경유 확인 실패 — 세 경우 모두 upstream 이 옛 포트에 남고 옛 컨테이너가 계속 응답했다.

### 6-1. dev 서버 적용을 막는 것: 메모리 (3절 측정, 2026-12-11)

| 항목 | 값 |
|---|---|
| 인스턴스 메모리 / available | 1836MB / 355MB, 스왑 없음 |
| prod JVM RSS (`-Xms512m -Xmx1g`) | 710MB (힙 사용 336MB / 확보 512MB, Metaspace 121MB) |
| dev JVM RSS (`-Xms128m -Xmx384m`) | 388MB (힙 사용 73MB / 확보 128MB) |
| 로컬 겹침 구간 dev 컨테이너 2개 최대 | 각 372~402MiB, 합 773~788MiB |

dev blue/green 만 해도 겹치는 동안 dev JVM 1개(약 390MB)가 더 뜬다. available 355MB 보다 크고 Docker 데몬도 더 올라간다. OOM killer 는 RSS 가 가장 큰 프로세스부터 고르므로 **prod 가 죽을 수 있다.** prod 겹침(+710MB)은 지금 구성으로 불가능하다. 4-6 대응(스왑, 힙 축소, 배포 잠금) 또는 t4g.medium 결정이 먼저다.

DB 커넥션은 여유가 있다. 평상시 prod 10 + dev 5 = 15, prod 배포 겹침 25, dev 배포 겹침 20. 배포 잠금으로 둘이 동시에 겹치지 않는다. RDS `max_connections` 137, `Max_used_connections` 23(2026-09-14), 현재 18.
