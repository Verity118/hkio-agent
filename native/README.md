# 内置运行时（native/arm64-v8a）

这些文件是 **Termux** 的 Android aarch64 构建，不是本项目的源码。来源如下：

| 运行时文件 | 来源包 | 版本 | 许可 |
| --- | --- | --- | --- |
| libgh.so（原 `gh`） | gh | 2.108.0 | MIT |
| libssh.so（原 `ssh`）、libsshkeygen.so（原 `ssh-keygen`） | openssh | 10.6p2-1 | OpenSSH / BSD 风格 |
| libghio_crypto.so、libghio_ssl.so | openssl | 1:4.1.1 | Apache-2.0 |
| libghio_gssapi_krb5.so、libghio_krb5.so、libghio_k5crypto.so、libghio_krb5support.so、libghio_com_err.so | krb5 | 1.22.5 | MIT |
| libldns.so | ldns | 1.9.2-1 | BSD |
| libandroid-support.so | libandroid-support | 29-1 | BSD |
| libandroid-glob.so | libandroid-glob | 0.6-3 | BSD |
| libghio_resolv_wrapper.so | libresolv-wrapper | 1.1.8 | BSD |
| libghio_z.so（原 `libz.so.1`） | zlib | 1.4 | zlib |

处理步骤（维护者离线完成，产物已提交）：

1. 从 Termux 仓库下载 aarch64 `.deb` 并解包；
2. 把 `gh` / `ssh` / `ssh-keygen` 改名为 `libgh.so` / `libssh.so` / `libsshkeygen.so`
   （Android 安装时只有 `lib/` 下的文件会被解压并保留可执行权限）；
3. 把可能与系统库冲突的依赖改名（例如 `libcrypto.so.4` → `libghio_crypto.so`），
   修改主二进制与库的 `NEEDED`；
4. 每个 ELF 执行 `patchelf --set-rpath '$ORIGIN'`，改名后的库设置 `--set-soname`；
5. 权限 644（APK 内）；安装时由 Android 解压并设为 755。

注意：

- 这些是 Termux 构建，`ssh` 里部分默认路径指向 `/data/data/com.termux/files/usr/...`；
  App 里这些路径不存在，OpenSSH 会按默认值继续，`$HOME` / `TMPDIR` 由 App 传入。
- 内置 `gh` 不读 Termux 里 `gh auth login` 的登录状态，凭据由 App 通过 `GH_TOKEN` 传入。

文件合计约 52MB，压缩后约 18MB，是 APK 体积增大的原因。请遵守各上游许可。
