# 构建说明

## 环境

- JDK 17
- Android SDK：platform 33、build-tools 34.0.0
- 不需要安装 Gradle（使用仓库自带 Wrapper）

## 构建版本

```bash
# 自建版（不带任何中继地址）
./gradlew :app:assembleSelfhostedRelease

# 默认服务版（地址只在构建时注入）
CS_CLOUD_RELAY_BASE=https://relay.example.com/<path> \
  ./gradlew :app:assembleCloudRelease
```

可选：`CS_CLOUD_RELAY_SEED_IP` 为默认服务注入一个 DNS 种子 IP（仅 `cloud`）。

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
cd relay && npm test
./gradlew :app:testSelfhostedDebugUnitTest
./gradlew :app:testCloudDebugUnitTest -PCS_CLOUD_RELAY_BASE=https://relay.invalid
./gradlew :app:lintSelfhostedDebug
```

## 发布产物命名

CI 直接构建出的文件位于 `app/build/outputs/apk/<flavor>/release/app-<flavor>-release.apk`；
发布流水线在附加到 GitHub Release 时会重命名为
`CoinSentinel-<version>-selfhosted.apk` 与 `CoinSentinel-<version>-cloud.apk`，并生成 `SHA256SUMS.txt`。

## 输出

- `app/build/outputs/apk/cloud/release/app-cloud-release.apk`
- `app/build/outputs/apk/selfhosted/release/app-selfhosted-release.apk`
