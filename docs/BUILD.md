# 构建说明

## 环境

- JDK 17
- Android SDK：platform 33、build-tools 34.0.0
- 不需要安装 Gradle（使用仓库自带 Wrapper）

## 构建产物

```bash
# 调试包
./gradlew :app:assembleDebug

# 正式签名包
COIN_SIGNING_STRICT=true ./gradlew :app:assembleRelease
```

本仓库只构建自建中继版（`com.coinsentinel.oss.selfhosted`），不包含也不读取任何内置中继地址。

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
./gradlew :app:testDebugUnitTest
./gradlew :app:lintDebug
```

Robolectric 运行时（`android-all-instrumented`）由 `robolectric.dependency.repo.url` 指向 Maven Central 官方 CDN；
如果构建环境网络受限，需要保证该地址可访问或预先准备本地 Maven 缓存。

## 输出

- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release.apk`
