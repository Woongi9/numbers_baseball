# 빌드: ./gradlew bootJar -Pprofile=prod && docker build --platform linux/arm64 -t baseball:<tag> .
# 프로파일·비밀값은 이미지에 넣지 않는다. 실행 시 SPRING_PROFILES_ACTIVE 와 --env-file 로 주입한다.
# -Pprofile=local(기본값) jar 는 로컬 DB 설정이 박혀 있으니 쓰지 않는다.
FROM eclipse-temurin:21-jre-noble

RUN groupadd --system app && useradd --system --gid app --no-create-home app \
 && mkdir /logs && chown app:app /logs

ARG JAR=build/libs/baseball.jar
COPY --chown=app:app ${JAR} /app/app.jar

USER app
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
