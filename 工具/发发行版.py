#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把 app/SshServer.apk 挂到 Gitee 的 Bioszzz/ssh 发行版（tag = apk-v<versionName>）。

用法：
    python 工具/发发行版.py                  # 发版（源码先 commit/push 完再跑）
    python 工具/发发行版.py --dry-run
    python 工具/发发行版.py --notes-file x.md
    python 工具/发发行版.py --token-file <令牌文件>

令牌按顺序找：--token-file → 工具/ssh词元.txt → 工具/.gitee_token → 环境变量 GITEE_TOKEN。
★ 令牌一律走 ?access_token= 查询参数，Gitee 不认 Authorization 头。
★ 请求必须带 User-Agent，否则被反爬返 403 页面。
★ 绝不打印令牌内容。
"""
import io
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
APP = os.path.join(ROOT, "app")

GITEE_API = "https://gitee.com/api/v5"
GITEE_REPO = "Bioszzz/ssh"
BRANCH = "master"
APK = os.path.join(APP, "SshServer.apk")
MANIFEST = os.path.join(APP, "AndroidManifest.xml")


def read_version():
    with io.open(MANIFEST, encoding="utf-8") as f:
        txt = f.read()
    name = re.search(r'android:versionName="([^"]+)"', txt)
    code = re.search(r'android:versionCode="([^"]+)"', txt)
    if not name:
        raise SystemExit("[错误] AndroidManifest.xml 里找不到 versionName")
    return name.group(1), (code.group(1) if code else "?")


def tag_of(ver):
    return "apk-v" + ver


def gitee_token(argv):
    if "--token-file" in argv:
        cands = [argv[argv.index("--token-file") + 1]]
    else:
        cands = [os.path.join(HERE, "ssh词元.txt"),
                 os.path.join(HERE, ".gitee_token")]
    for path in cands:
        if os.path.isfile(path):
            with io.open(path, encoding="utf-8") as f:
                tok = f.read().strip()
            if tok:
                return tok, path
    tok = (os.environ.get("GITEE_TOKEN") or "").strip()
    if tok:
        return tok, "环境变量 GITEE_TOKEN"
    raise SystemExit(
        "[错误] 没有 Gitee 令牌。写进 工具/ssh词元.txt 或用 --token-file 指定，\n"
        "  也可以用环境变量 GITEE_TOKEN。仓库范围要包含 %s。" % GITEE_REPO)


def _api(url, token, method="GET", payload=None, raw=None, ctype=None):
    sep = "&" if "?" in url else "?"
    url = url + sep + "access_token=" + urllib.parse.quote(token)
    if raw is not None:
        data = raw
    elif payload is not None:
        data = json.dumps(payload).encode("utf-8")
    else:
        data = None
    headers = {"User-Agent": "sshserver-release"}
    if ctype:
        headers["Content-Type"] = ctype
    elif data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            body = r.read()
            return r.status, (json.loads(body.decode("utf-8")) if body else {})
    except urllib.error.HTTPError as e:
        return e.code, {"error": e.read().decode("utf-8", "replace")[:600]}


def _multipart(field, filename, blob, mime="application/vnd.android.package-archive"):
    boundary = "----sshserver" + uuid.uuid4().hex
    out = [("--" + boundary + "\r\n").encode(),
           ('Content-Disposition: form-data; name="%s"; filename="%s"\r\n'
            % (field, filename)).encode(),
           ("Content-Type: %s\r\n\r\n" % mime).encode(),
           blob,
           ("\r\n--" + boundary + "--\r\n").encode()]
    return b"".join(out), "multipart/form-data; boundary=" + boundary


def default_notes(ver):
    return ("SSH 服务端 %s\n\n"
            "独立 app + 前台服务（dataSync + mediaPlayback）+ 忽略电池优化申请，sshd 跑在自己 uid 下，不再受 Termux 被冻的牵连。\n"
            "0.0.7 新增：前台服务加 mediaPlayback 类型 + MediaSession + 循环播放听不见的极低幅保活音频，"
            "让华为把本应用当成正在播放的媒体应用，避免切后台被冻结。\n\n"
            "装法：把 APK 拷到手机点开，允许安装未知来源。\n"
            "用法：打开 app → 给「所有文件访问」授权 → 添加公钥（粘贴 ~/.ssh/id_ed25519.pub 整行）→ 启动服务（默认端口 8022）。\n"
            "工作目录默认 /storage/emulated/0/我的工具/ssh，可在界面里更改；公钥、主机密钥、日志、心跳都在里面。\n\n"
            "华为 / 荣耀必做：应用启动管理改「手动管理」三个开关全开、电池优化加白名单、最近任务加锁。\n"
            "界面里的「后台保活」卡片可以一键请求忽略电池优化、以及打开本应用设置。\n"
            "包名 com.biozzz.sshserver。\n" % ver)


def main(argv):
    ver, code = read_version()
    tag = tag_of(ver)
    asset_name = "SshServer-%s.apk" % ver
    dry = "--dry-run" in argv

    print("版本 %s（versionCode %s）  附件 %s" % (ver, code, asset_name))
    if not os.path.isfile(APK):
        raise SystemExit("[错误] 没有 %s，先跑 sh app/build.sh" % APK)
    size = os.path.getsize(APK)

    notes = None
    if "--notes-file" in argv:
        p = argv[argv.index("--notes-file") + 1]
        with io.open(p, encoding="utf-8") as f:
            notes = f.read().strip()
    notes = notes or default_notes(ver)

    if dry:
        print("[dry-run] repo=%s tag=%s branch=%s apk=%d 字节" % (GITEE_REPO, tag, BRANCH, size))
        return 0

    token, src = gitee_token(argv)
    print("令牌来源：%s（长度 %d，不打印内容）" % (src, len(token)))
    base = "%s/repos/%s" % (GITEE_API, GITEE_REPO)

    _c, info = _api("%s/releases/tags/%s" % (base, tag), token)
    rid = info.get("id") if isinstance(info, dict) else None
    if rid:
        print("已有 %s 的发行版（id=%s），复用" % (tag, rid))
        _api("%s/releases/%d" % (base, rid), token, method="PATCH",
             payload={"body": notes, "name": "SSH 服务端 %s" % ver})
    else:
        _c, info = _api("%s/releases" % base, token, method="POST", payload={
            "tag_name": tag,
            "name": "SSH 服务端 %s" % ver,
            "body": notes,
            "target_commitish": BRANCH,
            "prerelease": False,
        })
        rid = info.get("id") if isinstance(info, dict) else None
        if not rid:
            _c2, _i2 = _api("%s/releases/tags/%s" % (base, tag), token)
            rid = _i2.get("id") if isinstance(_i2, dict) else None
        if not rid:
            print("[错误] 建发行版失败 HTTP %s：%s"
                  % (_c, (info or {}).get("error") if isinstance(info, dict) else info))
            return 1
        print("已创建发行版（id=%s）" % rid)

    _c, files = _api("%s/releases/%d/attach_files" % (base, rid), token)
    if isinstance(files, list):
        for a in files:
            if a.get("name") == asset_name:
                _api("%s/releases/%d/attach_files/%s" % (base, rid, a.get("id")),
                     token, method="DELETE")
                print("删掉旧附件：%s" % asset_name)

    with open(APK, "rb") as f:
        blob = f.read()
    body, ctype = _multipart("file", asset_name, blob)
    _c, info = _api("%s/releases/%d/attach_files" % (base, rid), token,
                    method="POST", raw=body, ctype=ctype)
    if _c not in (200, 201):
        print("[错误] 上传失败 HTTP %s：%s" % (_c, (info or {}).get("error")))
        return 1
    url = info.get("browser_download_url") or info.get("download_url") or ""
    print("上传成功：%s（%d 字节）" % (url, len(blob)))
    print("发行版页：https://gitee.com/%s/releases/tag/%s" % (GITEE_REPO, tag))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))