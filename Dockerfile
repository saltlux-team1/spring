FROM eclipse-temurin:21-jdk AS build

WORKDIR /workspace
COPY gradlew build.gradle settings.gradle ./
COPY gradle/ gradle/
COPY src/ src/

RUN chmod +x gradlew && ./gradlew --no-daemon bootJar

# 자료에서 글자를 뽑는 kordoc (JOB-02)
FROM node:24-bookworm-slim AS kordoc

WORKDIR /kordoc
COPY tools/kordoc/package.json tools/kordoc/package-lock.json tools/kordoc/.npmrc ./
# 다른 운영체제용 글자 인식 파일은 쓰지 않아 지운다 (약 220MB)
RUN npm ci --omit=dev \
    && rm -rf node_modules/onnxruntime-node/bin/napi-v*/darwin node_modules/onnxruntime-node/bin/napi-v*/win32

FROM eclipse-temurin:21-jre

WORKDIR /app
COPY --from=kordoc /usr/local/bin/node /usr/local/bin/node
COPY --from=kordoc /kordoc/node_modules tools/kordoc/node_modules
COPY --from=build /workspace/build/libs/*.jar app.jar

# 글자 인식 모델은 그림을 처음 읽을 때 여기에 내려받는다
ENV KORDOC_MODEL_CACHE=/app/kordoc-models
RUN mkdir -p /app/kordoc-models && chown 10001:10001 /app/kordoc-models

USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
