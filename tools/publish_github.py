#!/usr/bin/env python3
"""由 tools/release.ps1 调用：创建/更新 GitHub Release 并上传 APK。

只使用 Python 标准库；GitHub token 通过 `git credential fill` 从本机已配置的 git 凭据中读取，
不需要也不应该把 token 写进仓库或命令行参数。
"""
import argparse
import hashlib
import json
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

REPO = "YSKDHDDD/LocalMangaReader"
API = "https://api.github.com"
UPLOADS = "https://uploads.github.com"
ASSET_TYPE = "application/vnd.android.package-archive"


class ApiError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code
        self.message = message


def git_token():
    try:
        p = subprocess.run(
            ["git", "credential", "fill"],
            input="protocol=https\nhost=github.com\n\n",
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=30,
        )
    except OSError as e:
        raise SystemExit("无法执行 git：%s" % e)
    for line in p.stdout.splitlines():
        if line.startswith("password="):
            token = line.split("=", 1)[1].strip()
            if token:
                return token
    raise SystemExit("未能从 git 凭据读取 GitHub token（请确认本机已登录 GitHub / 配置了 credential helper）")


def api(token, method, url, data=None, ctype="application/json"):
    headers = {
        "Authorization": "Bearer " + token,
        "Accept": "application/vnd.github+json",
        "User-Agent": "LocalMangaReader-release-script",
    }
    if data is not None:
        headers["Content-Type"] = ctype
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=180) as resp:
            body = resp.read()
            return json.loads(body.decode("utf-8")) if body else None
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")[:800]
        raise ApiError(e.code, "%s %s 失败：HTTP %s\n%s" % (method, url, e.code, detail))
    except urllib.error.URLError as e:
        raise ApiError(0, "网络请求失败：%s %s\n%s" % (method, url, e))


def main():
    ap = argparse.ArgumentParser(description="创建/更新 GitHub Release 并上传安装包")
    ap.add_argument("--tag", required=True, help="如 v2.2")
    ap.add_argument("--name", default="", help="Release 标题，默认「<tag> · 本地漫画」")
    ap.add_argument("--body-file", required=True, help="Release 说明正文（UTF-8 Markdown 文件）")
    ap.add_argument("--asset", required=True, help="要上传的 APK 路径")
    ap.add_argument("--asset-name", required=True, help="GitHub 上的资产文件名，如 LocalMangaReader-v2.2.apk")
    ap.add_argument("--target", default="", help="目标提交 SHA/分支（新建 Release 时使用）")
    ap.add_argument("--dry-run", action="store_true", help="只检查凭据/已有 Release 并打印计划，不实际写入 GitHub")
    args = ap.parse_args()

    name = args.name or "%s · 本地漫画" % args.tag
    with open(args.body_file, "r", encoding="utf-8") as f:
        body = f.read().strip()
    with open(args.asset, "rb") as f:
        blob = f.read()
    sha = hashlib.sha256(blob).hexdigest()
    print("本地安装包：%s（%s 字节）" % (args.asset_name, format(len(blob), ",")))
    print("SHA-256：%s" % sha)

    token = git_token()

    existing = None
    try:
        existing = api(token, "GET", "%s/repos/%s/releases/tags/%s" % (API, REPO, urllib.parse.quote(args.tag)))
    except ApiError as e:
        if e.code != 404:
            raise SystemExit(e.message)

    if existing:
        rid = existing["id"]
        html_url = existing["html_url"]
        print("已存在 Release：%s（将更新说明并处理同名安装包）" % html_url)
        if args.dry_run:
            print("将更新 Release 标题/说明，并确保安装包 %s 为最新" % args.asset_name)
            return
        rel = api(
            token,
            "PATCH",
            "%s/repos/%s/releases/%s" % (API, REPO, rid),
            json.dumps({"name": name, "body": body, "make_latest": "true"}).encode("utf-8"),
        )
        rid = rel["id"]
        html_url = rel["html_url"]
    else:
        payload = {
            "tag_name": args.tag,
            "name": name,
            "body": body,
            "draft": False,
            "prerelease": False,
            "make_latest": "true",
        }
        if args.target:
            payload["target_commitish"] = args.target
        if args.dry_run:
            print("将创建 Release %s（标题：%s），并上传 %s" % (args.tag, name, args.asset_name))
            return
        rel = api(
            token,
            "POST",
            "%s/repos/%s/releases" % (API, REPO),
            json.dumps(payload).encode("utf-8"),
        )
        rid = rel["id"]
        html_url = rel["html_url"]
        print("已创建 Release：%s" % html_url)

    assets = api(token, "GET", "%s/repos/%s/releases/%s/assets?per_page=100" % (API, REPO, rid))
    skip_upload = False
    for asset in assets or []:
        if asset.get("name") != args.asset_name:
            continue
        digest = asset.get("digest") or ""
        if digest == "sha256:" + sha:
            print("同名安装包已存在且 SHA-256 一致，跳过上传：%s" % asset.get("browser_download_url"))
            skip_upload = True
            break
        if args.dry_run:
            print("将删除旧的同名安装包资产（id %s）并重新上传" % asset.get("id"))
            skip_upload = True
            break
        api(token, "DELETE", "%s/repos/%s/releases/assets/%s" % (API, REPO, asset.get("id")))
        print("已删除旧的同名安装包资产：%s" % args.asset_name)
        break

    if not skip_upload:
        upload_url = "%s/repos/%s/releases/%s/assets?name=%s" % (
            UPLOADS,
            REPO,
            rid,
            urllib.parse.quote(args.asset_name),
        )
        up = api(token, "POST", upload_url, blob, ASSET_TYPE)
        print(
            "已上传安装包：%s（%s 字节）\n下载地址：%s"
            % (up.get("name"), format(up.get("size", 0), ","), up.get("browser_download_url"))
        )

    print("Release 页面：%s" % html_url)


if __name__ == "__main__":
    try:
        main()
    except ApiError as exc:
        raise SystemExit(exc.message)
