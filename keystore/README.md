# 签名密钥

这个目录用于存放本地生成的签名密钥（`*.keystore`），**已被 .gitignore 忽略，不会提交**。

首次运行 `./build.sh` 会自动生成 `keystore/hkio.keystore`（别名 `Hkio`、密码 `android`）。
发布正式版请使用自己的密钥，并通过环境变量覆盖：

```bash
KEYSTORE=/path/to/your.keystore KS_ALIAS=Hkio KS_PASS=yourpass ./build.sh release
```
