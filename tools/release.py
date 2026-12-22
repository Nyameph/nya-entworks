#!/usr/bin/env python3
"""打包发布版（release 仓库专用，自包含）。

  python tools/release.py                      # 构建 jar + 生成发布文件夹（含 portable exe）
  python tools/release.py --no-shell           # 只构建 jar 与配置/空库，不做 jlink 与 exe
  python tools/release.py --no-build           # 复用 target 里现成的 jar
  python tools/release.py --jar PATH           # 用指定 jar
  python tools/release.py --emit-config DIR    # 只写 config/ 三份配置
  python tools/release.py --selftest           # 纯函数自测

产物默认落在 release-dist/（--release-dir 可改）。
"""
from __future__ import annotations

import argparse
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import zipfile
from pathlib import Path

for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8", errors="replace")
    except (AttributeError, ValueError):
        pass

ROOT = Path(__file__).resolve().parent.parent
SQLITE_DDL = ROOT / "src" / "main" / "resources" / "db" / "nya_entworks.sqlite.sql"
STAGED = ROOT / "desktop" / "build" / "staged"
DEFAULT_RELEASE_DIR = ROOT / "release-dist"
DEFAULT_VERSION_MARKER = "当前版本"
APP_NAME = "呜啊娱乐工坊"
BINARIES_MIRROR = "https://npmmirror.com/mirrors/electron-builder-binaries/"
JAR_ENTRY = "BOOT-INF/classes/db/nya_entworks.sqlite.sql"

OVERLAY_YAML = """\
# 呜啊娱乐工坊 —— 本机配置（覆盖层）。
nya-entworks:
  song:
    enabled: true
    song-dir: ''
    staging-dir: ''
    template-dir: ''
    only-original-dir: ''
    original-retired-dir: ''
  shout:
    enabled: true
    archived-dir: ''
    staging-dir: ''
"""

SECRET_YAML = """\
# 密钥文件 —— 这一份是空值版。需要的人按需填写，填完重启后端；不要提交。
nya-entworks:
  song:
    netease-cookie: ""
"""

RELEASE_YAML = """\
# 打包态使用：把数据源固定成工作区里的 SQLite 文件。
spring:
  datasource:
    driver-class-name: org.sqlite.JDBC
    url: jdbc:sqlite:./data/nya_entworks.sqlite
    username: ""
    password: ""
  sql:
    init:
      mode: always
      schema-locations: classpath:db/nya_entworks.sqlite.sql
"""

VERSION_MARKER_CONTENT = """\
这个文件夹是「呜啊娱乐工坊」的一个可发布版本。
双击「呜啊娱乐工坊-{version}.exe」即可使用，不用安装。

· 数据（数据库与你的配置）就放在这个文件夹里：
    data/nya_entworks.sqlite   数据库
    config/                    配置
  整个文件夹拷到别处、整个删掉都是安全的；升级时留下这两处、其余换掉即可。

· 第一次打开请去左下角「系统配置」把自己机器上的目录填上，填完点「保存并重启后端」。
"""


def say(msg: str) -> None:
    print("[release] " + msg, flush=True)


def run(argv: list[str], cwd: Path = ROOT, env: dict | None = None,
        capture: bool = False) -> subprocess.CompletedProcess:
    full = ["cmd", "/c", *argv] if os.name == "nt" else argv
    return subprocess.run(full, cwd=str(cwd), env=env, text=True,
                          encoding="utf-8", errors="replace", capture_output=capture)


def read_version() -> str:
    pom = (ROOT / "pom.xml").read_text(encoding="utf-8")
    art = re.search(r"<artifactId>\s*nya-entworks\s*</artifactId>", pom)
    if not art:
        raise SystemExit("pom.xml 里找不到 nya-entworks 的 artifactId")
    tail = re.sub(r"<!--.*?-->", "", pom[art.end():], flags=re.S)
    m = re.search(r"<version>\s*([^<]+?)\s*</version>", tail)
    if not m:
        raise SystemExit("pom.xml 里找不到版本号")
    return m.group(1).strip()


def write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text.replace("\r\n", "\n"), encoding="utf-8", newline="\n")


def write_config_files(config_dir: Path) -> None:
    write_text(config_dir / "nya-entworks.yaml", OVERLAY_YAML)
    write_text(config_dir / "application-secret.yaml", SECRET_YAML)
    write_text(config_dir / "application-release.yaml", RELEASE_YAML)


def make_empty_sqlite(path: Path, ddl: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists():
        path.unlink()
    conn = sqlite3.connect(str(path))
    try:
        conn.executescript(ddl)
        conn.commit()
    finally:
        conn.close()


def assert_free_to_replace(path: Path, hint: str) -> None:
    if not path.is_file():
        return
    probe = path.with_name(path.name + ".lockprobe")
    try:
        os.replace(path, probe)
    except OSError as exc:
        raise SystemExit(f"{path.name} 改不动名（{exc.strerror or exc}）—— 它正被别的进程占着。\n{hint}")
    os.replace(probe, path)


def assert_target_not_locked(target_dir: Path) -> None:
    if not target_dir.is_dir():
        return
    for jar in sorted(target_dir.glob("*.jar")):
        assert_free_to_replace(
            jar,
            "  十有八九是桌面壳还开着：它起的 java 进程持有这个 jar。\n"
            "  请先关掉那个窗口，再跑本脚本。")


def assert_jar_carries_sqlite_ddl(jar: Path) -> None:
    with zipfile.ZipFile(jar) as zf:
        if JAR_ENTRY in zf.namelist():
            return
        raise SystemExit(
            f"{jar.name} 里没有 {JAR_ENTRY} —— 这是旧 jar，请去掉 --no-build 重新构建。")


def find_jdk() -> Path:
    def usable(p: Path) -> bool:
        return (p / "bin" / "java.exe").is_file() and (p / "bin" / "jlink.exe").is_file()

    def major(p: Path) -> int:
        r = run([str(p / "bin" / "java.exe"), "-version"], capture=True)
        m = re.search(r'version "(\d+)', (r.stderr or "") + (r.stdout or ""))
        return int(m.group(1)) if m else 0

    candidates: list[Path] = []
    marker = ROOT / "desktop" / "java-home.txt"
    if marker.is_file():
        candidates.append(Path(marker.read_text(encoding="utf-8").strip()))
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"]))
    for base in (Path(r"C:\Program Files\Eclipse Adoptium"),
                 Path(r"C:\Program Files\Java"),
                 Path(r"C:\Program Files\Microsoft")):
        if base.is_dir():
            candidates += sorted(base.glob("jdk*"))
    ok = [c for c in candidates if usable(c)]
    for c in ok:
        if major(c) >= 25:
            say(f"JDK：{c}（Java {major(c)}）")
            return c
    raise SystemExit(
        "找不到 Java 25 的 JDK（要能编译本项目的 JDK，不是只跑 java 的运行时）。\n"
        "装一个 Temurin 25，或者把 JDK 根目录写进 desktop/java-home.txt 一行。")


def pack_portable(desktop: Path, dist: Path) -> None:
    env = dict(os.environ)
    env.setdefault("ELECTRON_BUILDER_BINARIES_MIRROR", BINARIES_MIRROR)
    say(f"工具包镜像：{env['ELECTRON_BUILDER_BINARIES_MIRROR']}")
    attempts = [
        ("", ["npx", "electron-builder", "--win", "portable"]),
        ("（跳过写 exe 资源）", ["npx", "electron-builder", "--win", "portable",
                                "-c.win.signAndEditExecutable=false"]),
    ]
    code = 0
    for note, argv in attempts:
        if note:
            say("重试一次" + note + "……")
            shutil.rmtree(dist, ignore_errors=True)
        code = run(argv, cwd=desktop, env=env).returncode
        if code == 0:
            return
    raise SystemExit(
        f"electron-builder 两次都失败（最后一次退出码 {code}）。\n"
        "  若是连接超时，设 ELECTRON_BUILDER_BINARIES_MIRROR 换个以 / 结尾的镜像再试。")


def selftest() -> int:
    ok = 0
    assert read_version().count(".") == 2; ok += 1
    assert read_version_test(); ok += 1
    assert "song:" in OVERLAY_YAML and "shout:" in OVERLAY_YAML; ok += 1
    ddl = SQLITE_DDL.read_text(encoding="utf-8")
    assert "CREATE TABLE" in ddl and "CREATE INDEX" in ddl; ok += 1
    conn = sqlite3.connect(":memory:")
    try:
        conn.executescript(ddl)
        names = {r[0] for r in conn.execute("select name from sqlite_master where type='table'")}
        assert "song_group" in names and "shout_group" in names and "async_task" in names
    finally:
        conn.close()
    ok += 1
    print(f"release.py 自测：{ok} 条全过")
    return 0


def read_version_test() -> bool:
    pom = '<artifactId>nya-entworks</artifactId>\n<!-- c -->\n<version>9.8.7</version>'
    art = re.search(r"<artifactId>\s*nya-entworks\s*</artifactId>", pom)
    tail = re.sub(r"<!--.*?-->", "", pom[art.end():], flags=re.S)
    return re.search(r"<version>\s*([^<]+?)\s*</version>", tail).group(1) == "9.8.7"


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(usage=__doc__)
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--emit-config", metavar="DIR")
    ap.add_argument("--no-build", action="store_true")
    ap.add_argument("--jar", metavar="PATH")
    ap.add_argument("--no-shell", action="store_true")
    ap.add_argument("--release-dir", default=str(DEFAULT_RELEASE_DIR))
    args = ap.parse_args(argv)

    if args.selftest:
        return selftest()
    if args.emit_config:
        write_config_files(Path(args.emit_config) / "config")
        say(f"三份配置已生成 → {Path(args.emit_config) / 'config'}")
        return 0

    version = read_version()
    say(f"版本号 {version}（真源 pom.xml）")
    release_dir = Path(args.release_dir)
    jar = Path(args.jar) if args.jar else ROOT / "target" / f"nya-entworks-{version}.jar"
    assert_free_to_replace(
        release_dir / f"{APP_NAME}-{version}.exe",
        "  十有八九是上一版还没关掉：portable 一运行就会占住它自己那个文件。")

    jdk = find_jdk()
    env = dict(os.environ, JAVA_HOME=str(jdk))

    if args.jar:
        say(f"用指定的 jar：{jar}")
    elif args.no_build:
        say(f"跳过构建，用现成的 {jar.name}")
    else:
        assert_target_not_locked(ROOT / "target")
        say("构建后端（mvnw clean package -DskipTests）……")
        if run(["mvnw.cmd", "clean", "package", "-DskipTests"], env=env).returncode != 0:
            raise SystemExit("后端构建失败")
    if not jar.is_file():
        raise SystemExit(f"没有找到 {jar}")
    assert_jar_carries_sqlite_ddl(jar)

    ddl = SQLITE_DDL.read_text(encoding="utf-8")
    release_dir.mkdir(parents=True, exist_ok=True)
    db_path = release_dir / "data" / "nya_entworks.sqlite"
    make_empty_sqlite(db_path, ddl)
    say(f"空库已生成 → {db_path}")
    write_config_files(STAGED / "config")
    write_config_files(release_dir / "config")
    say(f"配置已生成 → {release_dir / 'config'}")
    write_text(release_dir / (DEFAULT_VERSION_MARKER + version),
               VERSION_MARKER_CONTENT.format(version=version))

    if args.no_shell:
        say("（--no-shell：不做 jlink 与 electron-builder）")
        say(f"完成：{release_dir}")
        return 0

    jre = STAGED / "jre"
    if jre.exists():
        shutil.rmtree(jre)
    jre.parent.mkdir(parents=True, exist_ok=True)
    say("jlink 裁剪 JRE……")
    if run([str(jdk / "bin" / "jlink.exe"), "--add-modules",
            ",".join(["java.base", "java.logging", "java.sql", "java.naming", "java.management",
                      "java.instrument", "java.desktop", "java.security.jgss", "java.net.http",
                      "java.xml", "jdk.unsupported", "jdk.crypto.ec", "jdk.zipfs", "java.compiler",
                      "jdk.crypto.cryptoki"]),
            "--strip-debug", "--no-header-files", "--no-man-pages", "--compress=zip-6",
            "--output", str(jre)]).returncode != 0:
        raise SystemExit("jlink 失败")

    STAGED.mkdir(parents=True, exist_ok=True)
    shutil.copy2(jar, STAGED / "app.jar")
    icon_png = ROOT / "desktop" / "icon.png"
    icon_ico = ROOT / "desktop" / "build" / "icon.ico"
    if icon_png.is_file():
        try:
            from PIL import Image
            icon_ico.parent.mkdir(parents=True, exist_ok=True)
            Image.open(icon_png).save(icon_ico, sizes=[(256, 256), (128, 128), (64, 64),
                                                        (48, 48), (32, 32), (16, 16)])
            say("图标 → desktop/build/icon.ico")
        except ImportError:
            if not icon_ico.is_file():
                raise SystemExit("需要 Pillow 生成 .ico，或手工放一份 desktop/build/icon.ico")

    say("electron-builder 打包 portable exe……")
    desktop = ROOT / "desktop"
    if not (desktop / "node_modules" / "electron-builder").is_dir():
        say("装依赖（npm install，第一次要几分钟）……")
        if run(["npm", "install", "--no-audit", "--no-fund"], cwd=desktop).returncode != 0:
            raise SystemExit("npm install 失败")
    dist = desktop / "dist"
    if dist.is_dir():
        shutil.rmtree(dist, ignore_errors=True)
    pack_portable(desktop, dist)

    expected = dist / f"{APP_NAME}-{version}.exe"
    if not expected.is_file():
        found = [p.name for p in dist.glob("*.exe")] if dist.is_dir() else []
        raise SystemExit(f"没生成 {expected.name}，dist 里只有 {found or '（空）'}")
    target = release_dir / expected.name
    try:
        shutil.copy2(expected, target)
    except PermissionError as exc:
        raise SystemExit(f"复制不到 {target}（{exc.strerror or exc}）—— 那个文件正被占着，关掉它再跑。")
    say(f"exe → {target}")
    for intermediate in (STAGED, dist / "win-unpacked"):
        if intermediate.is_dir() and not intermediate.is_symlink():
            shutil.rmtree(intermediate)
    say(f"完成：{release_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
