# 呜啊娱乐工坊

单机网页应用：歌曲与喊麦的归档、评分、填词工具，数据落在本地 SQLite。

## 环境

- JDK 25（编译与运行）
- Node.js（只有打包桌面壳时需要）
- Python 3（只有打包桌面壳时需要）

## 源码直接运行

```powershell
.\mvnw.cmd spring-boot:run
```

启动后打开 <http://127.0.0.1:50721>。首次运行会在 `data/` 下建 SQLite 库，
在左下角「系统配置」填好本机的歌曲目录、待打分目录等路径并保存，重启后端生效。

## 测试

```powershell
.\mvnw.cmd test
```

## 打包发布版（portable exe）

```powershell
python tools/release.py
```

产物默认在 `release-dist/`（可用 `--release-dir` 指定）。打包前先关掉正在运行的桌面壳窗口。

## 目录

- `src/` 后端与前端源码
- `desktop/` Electron 桌面壳
- `config/` 默认配置（`nya-entworks.yaml` 受版本控制；`application-secret.yaml` 为本机密钥，不提交）
- `tools/` 打包与辅助脚本
