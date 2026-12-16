#!/usr/bin/env python3
"""Generate the CarDeck GitHub Pages homepage from site/config.json and CHANGELOG.md."""
from __future__ import annotations

import json
import os
import re
import subprocess
from html import escape as e
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SITE = ROOT / "site"
CHANGELOG = ROOT / "CHANGELOG.md"

PACKAGES = (
    ("desktop", "桌面", "桌面 + 桌面设置 + CarPlay", "com.cardeck.launcher", "只替换桌面，保留原厂 SystemUI"),
    ("desktop-tv", "桌面 + 直播", "基础 + 电视直播", "com.cardeck.launcher", "独立桌面，带 IPTV"),
    ("desktop-systemui", "系统界面", "基础 + SystemUI", "com.android.systemui", "替换原厂 SystemUI"),
    ("full", "完整版", "基础 + SystemUI + 电视直播", "com.android.systemui", "全部模块"),
)


def detect_repository(config: dict) -> str:
    env = os.environ.get("GITHUB_REPOSITORY", "").strip()
    if env:
        return env
    configured = str(config.get("github_repository", "")).strip()
    if configured:
        return configured
    try:
        url = subprocess.check_output(
            ["git", "remote", "get-url", "origin"],
            cwd=ROOT,
            text=True,
            stderr=subprocess.DEVNULL,
        ).strip()
    except (subprocess.CalledProcessError, FileNotFoundError):
        url = ""
    match = re.search(r"github\.com[:/]([^/]+)/([^/.]+?)(?:\.git)?$", url)
    if match:
        return f"{match.group(1)}/{match.group(2)}"
    return ""


def parse_changelog(path: Path) -> list[tuple[str, list[str]]]:
    if not path.is_file():
        return []
    versions: list[tuple[str, list[str]]] = []
    current: str | None = None
    bullets: list[str] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.startswith("## "):
            if current is not None:
                versions.append((current, bullets))
            current = line[3:].strip()
            bullets = []
        elif current is not None and line.startswith("- "):
            bullets.append(line[2:].strip())
    if current is not None:
        versions.append((current, bullets))
    return versions


def md_inline(text: str) -> str:
    text = e(text)
    text = re.sub(r"`([^`]+)`", r"<code>\1</code>", text)
    text = re.sub(r"\*\*([^*]+)\*\*", r"<strong>\1</strong>", text)
    text = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", r'<a href="\2">\1</a>', text)
    return text


def main() -> None:
    config = json.loads((SITE / "config.json").read_text(encoding="utf-8-sig"))
    version = str(config["version"])
    tag = str(config.get("tag") or f"v{version}")
    repo = detect_repository(config)
    release = f"https://github.com/{repo}/releases/tag/{tag}" if repo else ""
    repo_url = f"https://github.com/{repo}" if repo else ""

    downloads = []
    for slug, title, includes, package, scene in PACKAGES:
        asset = f"CarDeck-v{version}-{slug}-release.apk"
        href = f"https://github.com/{repo}/releases/download/{tag}/{asset}" if repo else ""
        action = f'<a href="{e(href)}">下载</a>' if href else '<span class="wait">待发布</span>'
        downloads.append(
            "<div class=\"pkg\">"
            f"<div><strong>{e(title)}</strong><span>{e(includes)} · {e(scene)}</span>"
            f"<code>{e(package)}</code></div>"
            f"{action}"
            "</div>"
        )

    notes = []
    for _label, bullets in parse_changelog(CHANGELOG)[:1]:
        notes.extend(f"<li>{md_inline(item)}</li>" for item in bullets)

    source_link = f'<a href="{e(repo_url)}">源代码</a>' if repo_url else ""
    release_link = f'<a href="{e(release)}">Release</a>' if release else ""

    page = f"""<!DOCTYPE html>
<html lang="zh-Hans">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>CarDeck</title>
  <meta name="description" content="CarDeck 适配长安 CS75 Plus 2020 款车机，包含桌面、桌面设置与 CarPlay。不保证兼容其它系统。">
  <link rel="stylesheet" href="assets/site.css">
</head>
<body>
  <div class="wrap">
    <header>
      <a class="mark" href="./">CARDECK</a>
      <nav>
        <a href="#packages">发行包</a>
        <a href="#install">安装</a>
        <a href="#usage">使用</a>
        <a href="#notes">变更</a>
        {source_link}
        {release_link}
      </nav>
    </header>
    <section class="hero">
      <p class="kicker">运动 · 夜间</p>
      <h1>CarDeck</h1>
      <p class="lede">适配长安 CS75 Plus 2020 款车机，不保证兼容其它系统。基础是桌面、桌面设置和 CarPlay，SystemUI 与电视直播按需选配。</p>
      <p class="meta">{e(tag)}</p>
    </section>
    <div class="base">
      <div>
        <h2>桌面</h2>
        <p>车辆、空调、媒体、导航和手机互联，以及自适应应用网格。</p>
      </div>
      <div>
        <h2>桌面设置</h2>
        <p>主题、壁纸、布局、CarPlay 连接和可导出的诊断报告。</p>
      </div>
      <div>
        <h2>CarPlay</h2>
        <p>有线与无线连接。进入画面后直接显示视频。</p>
      </div>
    </div>
    <section id="packages">
      <h2>发行包</h2>
      <div class="panel">
        {''.join(downloads)}
      </div>
    </section>
    <section id="install">
      <h2>安装</h2>
      <ol class="steps">
        <li>停车并断开 CarPlay。下载对应 APK，用 <code>SHA256SUMS.txt</code> 核对。</li>
        <li>安装前先用 ES 文件浏览器把 <code>/system/app</code> 里的原厂文件备份出来，尤其是 <code>systemui.apk</code>。出现问题时把备份复制回去即可回滚。</li>
        <li>首次安装「桌面」或「桌面 + 直播」可保留原厂系统界面。已有 CarDeck 的用户请优先选择相同发行组合，核对包名、签名和共享 UID。</li>
        <li>首次部署「系统界面」或「完整版」时，需要替换 <code>/system/app/systemui.apk</code>，然后重启车机。已有同签名版本的用户可在桌面设置中检查更新。</li>
      </ol>
    </section>
    <section id="usage">
      <h2>使用</h2>
      <ul class="notes">
        <li><strong>桌面</strong>：按主页键进入。左右切换车辆、胎压、空调、媒体、导航、天气和手机互联，应用网格按屏幕自适应，侧边轨道放常用应用。不替换系统界面时，内容从左侧 144 像素开始，避开原厂导航。</li>
        <li><strong>手势</strong>：左缘内滑返回，底部上滑回桌面，底部按住打开最近任务。底部和顶部各有一条短提示。不带 SystemUI 的包也可以用。</li>
        <li><strong>桌面设置</strong>：在应用列表中打开「桌面设置」。可切换经典、运动、简约和日间、夜间、自动，更换本地或在线壁纸，预览布局，替换应用图标，并管理 CarPlay 连接。</li>
        <li><strong>CarPlay</strong>：从桌面的手机互联卡片进入。设备名和默认热点名是 CarDeck，支持 USB 有线与无线。进入后直接显示手机画面；失败时可重试或返回桌面。连接后，下一曲和上一曲在后台也交给 CarPlay；车机正在播本地音乐时不接管。</li>
        <li><strong>诊断</strong>：在桌面设置中生成已脱敏的诊断报告，可导出到 U 盘、在应用内预览，或用手机扫码下载。</li>
        <li><strong>系统界面</strong>：安装带 SystemUI 的包后，下拉可打开控制中心、通知、空调，以及音量、亮度和大灯高度。</li>
        <li><strong>电视直播</strong>：安装带直播的包后，从应用列表进入，添加 M3U 或 TXT 源。同一频道可切换线路。</li>
        <li><strong>更新与回滚</strong>：桌面设置里可以打开「有更新时提示」。打开后回到桌面每天最多提示一次；更新包通过 HTTPS 下载到应用私有目录，经包名、同证书签名与 SHA-256 校验后安装并覆盖当前包，不直接改 <code>/system/app</code> 里的原厂文件；关于页支持一键恢复原厂备份。</li>
      </ul>
    </section>
    <section id="notes">
      <h2>v{e(version)} 变更</h2>
      <ul class="notes">{''.join(notes)}</ul>
    </section>
    <footer>
      <span>CarPlay 归 Apple Inc. 所有。</span>
      <span>{release_link}</span>
    </footer>
  </div>
</body>
</html>
"""
    (SITE / "index.html").write_text(page, encoding="utf-8")
    where = repo or "未配置仓库"
    print(f"Generated site/index.html for {where} ({tag})")


if __name__ == "__main__":
    main()
