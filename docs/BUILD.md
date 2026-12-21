# 构建说明

## 环境

- JDK 17
- Android SDK：platform 33、build-tools 34.0.0
- 不需要安装 Gradle（使用仓库自带 Wrapper）

## 构建版本

```bash
# 自建版（不带任何中继地址）
./gradlew :app:assembleSelfhostedRelease

# 默认中继版（地址只在构建时注入）
CS_CLOUD_RELAY_BASE=https://relay.example.com/<path> \
  ./gradlew :app:assembleCloudRelease
```

可选：`CS_CLOUD_RELAY_SEED_IP` 为默认中继注入一个 DNS 种子 IP（仅 `cloud`）。

## 签名

通过环境变量或 `~/.gradle/gradle.properties` 提供：

```properties
COIN_KEYSTORE=/absolute/path/to/release.jks
COIN_KEYSTORE_PASSWORD=***
COIN_KEY_ALIAS=coinsentinel
COIN_KEY_PASSWORD=***
COIN_SIGNING_STRICT=true
```

`COIN_SIGNING_STRICT=true` 时缺密钥会直接失败。不要提交 keystore、密码或 `local.properties`。

## 测试

```bash
./gradlew :app:testSelfhostedDebugUnitTest
```

## 输出

- `app/build/outputs/apk/cloud/release/app-cloud-release.apk`
- `app/build/outputs/apk/selfhosted/release/app-selfhosted-release.apk`
