#!/usr/bin/env python3
"""把所有 GitHub 仓库镜像到 GitCode。

由 .github/workflows/backup-all-repos.yml 调用。设计要点：

- GitHub 侧只用**只读**令牌（GH_BACKUP_TOKEN），拿到也删不了任何仓库。
- GitCode 侧只写备份仓库（GITCODE_TOKEN），动不了 GitHub。
- 每个仓库在 GitCode 建同名私有仓库，做完整 mirror（所有分支与 tag）。

幂等：仓库已存在时直接推；推送用 --prune 保证 refs 与源一致。
单个仓库失败不影响其他仓库，最后汇总失败列表并以非零退出码收尾，
让 Actions 页面能直接看到哪些没备份成功。
"""

import json
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

GH_API = "https://api.github.com"
GITCODE_API = "https://api.gitcode.com/api/v5"
USER_AGENT = "nox-repo-backup"


def http(method, url, token, header_name, body=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "application/json",
        header_name: token,
    }
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            text = resp.read().decode("utf-8")
            return resp.status, (json.loads(text) if text.strip() else {})
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")[:400]
    except Exception as e:
        return -1, str(e)[:200]


def list_github_repos(token, owner):
    """列出该账号名下的全部仓库（含私有）。"""
    repos = []
    page = 1
    while True:
        status, data = http(
            "GET",
            f"{GH_API}/user/repos?per_page=100&page={page}&affiliation=owner",
            f"Bearer {token}",
            "Authorization",
        )
        if status != 200 or not isinstance(data, list):
            print(f"  枚举仓库失败: {status} {data}")
            break
        repos.extend(data)
        if len(data) < 100:
            break
        page += 1
    return repos


def ensure_gitcode_repo(token, owner, name, description):
    """GitCode 上没有该仓库就建一个私有的。返回是否可用。"""
    quoted = urllib.parse.quote(name, safe="")
    status, data = http(
        "GET", f"{GITCODE_API}/repos/{owner}/{quoted}", token, "PRIVATE-TOKEN"
    )
    if status == 200:
        return True
    if status not in (404, 403, 400):
        # 未知状态时仍然尝试创建，避免因查询接口差异漏掉
        pass
    status, data = http(
        "POST",
        f"{GITCODE_API}/user/repos",
        token,
        "PRIVATE-TOKEN",
        {
            "name": name,
            "description": description[:200],
            "private": True,
            "auto_init": False,
        },
    )
    if status in (200, 201):
        return True
    # 已存在也算可用
    if status == 400 and "already" in str(data).lower():
        return True
    print(f"    ! 建 GitCode 仓库失败: {status} {data}")
    return False


def run_git(args, cwd=None):
    result = subprocess.run(args, cwd=cwd, capture_output=True, text=True)
    return result.returncode, (result.stdout + result.stderr)


def mirror(repo_name, gh_token, gitcode_token, gitcode_owner, source_owner, workdir):
    """clone --mirror 后用 GitCode 令牌推送。"""
    src = f"https://x-access-token:{gh_token}@github.com/{source_owner}/{repo_name}.git"
    dst = (
        f"https://oauth2:{gitcode_token}@gitcode.com/"
        f"{gitcode_owner}/{repo_name}.git"
    )
    path = os.path.join(workdir, repo_name + ".git")

    code, out = run_git(["git", "clone", "--mirror", "--quiet", src, path])
    if code != 0:
        return False, f"clone 失败: {out.strip()[:200]}"

    code, out = run_git(
        ["git", "push", "--prune", "--quiet", "--force", dst,
         "+refs/heads/*:refs/heads/*", "+refs/tags/*:refs/tags/*"],
        cwd=path,
    )
    if code != 0:
        return False, f"push 失败: {out.strip()[:200]}"

    # 只统计 ref 数，避免把令牌写进日志
    code, out = run_git(["git", "for-each-ref", "--format=%(refname)"], cwd=path)
    refs = len([l for l in out.splitlines() if l.strip()])
    return True, f"{refs} 个 ref"


def main() -> int:
    gh_token = os.environ.get("GH_BACKUP_TOKEN", "")
    gitcode_token = os.environ.get("GITCODE_TOKEN", "")
    gitcode_owner = os.environ.get("GITCODE_OWNER", "") or "m0_75261714"
    source_owner = os.environ.get("SOURCE_OWNER", "")
    only = [s.strip() for s in (os.environ.get("ONLY_REPOS") or "").split(",") if s.strip()]

    if not gh_token or not gitcode_token:
        print("缺少 GH_BACKUP_TOKEN 或 GITCODE_TOKEN")
        return 1

    repos = list_github_repos(gh_token, source_owner)
    if not repos:
        print("没枚举到任何仓库")
        return 1

    if only:
        repos = [r for r in repos if r["name"] in only]
        print(f"按参数只备份 {len(repos)} 个仓库")

    print(f"共 {len(repos)} 个仓库待备份 → gitcode.com/{gitcode_owner}/")
    workdir = os.environ.get("RUNNER_TEMP", "/tmp")
    ok, failed = 0, []

    for repo in repos:
        name = repo["name"]
        private = repo.get("private", True)
        print(f"\n[{name}] {'私有' if private else '公开'}")
        desc = repo.get("description") or f"mirror of {source_owner}/{name}"
        if not ensure_gitcode_repo(gitcode_token, gitcode_owner, name, desc):
            failed.append((name, "建仓库失败"))
            continue
        success, detail = mirror(
            name, gh_token, gitcode_token, gitcode_owner, source_owner, workdir
        )
        if success:
            print(f"  ✓ {detail}")
            ok += 1
        else:
            print(f"  ✗ {detail}")
            failed.append((name, detail))

    print(f"\n=== 汇总 ===\n成功 {ok} / {len(repos)}")
    if failed:
        print(f"失败 {len(failed)} 个：")
        for name, reason in failed:
            print(f"  - {name}: {reason}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
