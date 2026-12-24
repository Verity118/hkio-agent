# 第三方组件与许可

本项目的源代码以 MIT 许可发布（见 `LICENSE`）。此外，APK 内置了下列第三方二进制与数据：

| 组件 | 版本 | 许可 | 项目地址 |
| --- | --- | --- | --- |
| GitHub CLI (`gh`) | 2.108.0 | MIT | https://github.com/cli/cli |
| OpenSSH (`ssh`, `ssh-keygen`) | 10.6p2 | OpenSSH / BSD | https://www.openssh.com/ |
| OpenSSL | 1:4.1.1（Termux 包版本） | Apache-2.0 | https://www.openssl.org/ |
| MIT Kerberos (krb5) | 1.22.5 | MIT | https://web.mit.edu/kerberos/ |
| ldns | 1.9.2 | BSD | https://www.nlnetlabs.nl/projects/ldns/ |
| zlib | 1.4 | zlib | https://zlib.net/ |
| libandroid-support, libandroid-glob | 29-1 / 0.6-3 | BSD | https://github.com/termux/termux-packages |
| resolv_wrapper | 1.1.8 | BSD | https://github.com/rozmansi/resolv_wrapper |

这些二进制取自 **Termux** 的 Android aarch64 软件包，经过重命名/重新链接后放在 APK 的
`lib/arm64-v8a/` 中；来源包清单与处理步骤见 `native/README.md`。
各组件版权归其各自作者所有，完整许可文本请以上游项目为准。
