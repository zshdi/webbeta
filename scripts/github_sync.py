import os, sys, json, base64, hashlib, fnmatch, traceback, urllib.request, urllib.error, urllib.parse

ROOT = "/sdcard/Download/webhtv-beta"
REPO = "zshdi/webhtv-beta"
BRANCH = "main"
API = "https://api.github.com"
TOKEN_FILE = os.path.join(ROOT, "scripts", ".gh_token")
H = {}

def init(token):
    global H
    t = token or os.environ.get("GITHUB_TOKEN", "")
    if not t and os.path.exists(TOKEN_FILE): t = open(TOKEN_FILE, encoding="utf-8").read().strip()
    if not t: sys.exit("missing token")
    H = {"Authorization": "Bearer " + t, "Accept": "application/vnd.github+json",
         "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "webhtv-sync",
         "Content-Type": "application/json"}

def api(method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(API + path, data=data, method=method, headers=H)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read().decode()
            return json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        sys.exit("HTTP %s %s :: %s" % (e.code, path, e.read().decode()))

def blob_sha(b):
    return hashlib.sha1(b"blob " + str(len(b)).encode() + bytes([0]) + b).hexdigest()

def safe(rel):
    p = os.path.realpath(os.path.join(ROOT, rel))
    if not p.startswith(os.path.realpath(ROOT) + os.sep): sys.exit("path escapes workspace: " + rel)
    return p, os.path.relpath(p, ROOT).replace(os.sep, "/")

def get_ref():
    return api("GET", "/repos/%s/git/ref/heads/%s" % (REPO, BRANCH))["object"]["sha"]

def get_tree_sha(commit):
    return api("GET", "/repos/%s/git/commits/%s" % (REPO, commit))["tree"]["sha"]

def remote_tree():
    t = api("GET", "/repos/%s/git/trees/%s?recursive=1" % (REPO, get_tree_sha(get_ref())))
    return ({i["path"]: i["sha"] for i in t.get("tree", []) if i["type"] == "blob"}, t.get("truncated", False))

def load_ignores():
    rules = []
    for base, dirs, files in os.walk(ROOT):
        if ".gitignore" not in files: continue
        base_rel = os.path.relpath(base, ROOT).replace(os.sep, "/")
        if base_rel == ".": base_rel = ""
        for line in open(os.path.join(base, ".gitignore"), encoding="utf-8", errors="replace").read().splitlines():
            line = line.rstrip()
            if not line or line.startswith("#"): continue
            neg = line.startswith("!")
            if neg: line = line[1:]
            dir_only = line.endswith("/")
            if dir_only: line = line[:-1]
            if not line: continue
            rules.append((base_rel, line, neg, dir_only, "/" in line))
    return rules

def ignored(rel, rules):
    result = False
    for base_rel, pat, neg, dir_only, anchored in rules:
        if base_rel:
            if not rel.startswith(base_rel + "/"): continue
            sub = rel[len(base_rel) + 1:]
        else: sub = rel
        sp = sub.split("/")
        matched = False
        if anchored:
            for i in range(1, len(sp) + 1):
                if dir_only and i == len(sp): continue
                if fnmatch.fnmatchcase("/".join(sp[:i]), pat): matched = True; break
        else:
            for c in (sp[:-1] if dir_only else sp):
                if fnmatch.fnmatchcase(c, pat): matched = True; break
        if matched: result = not neg
    return result

def local_tree():
    rules = load_ignores()
    out = {}
    for base, dirs, files in os.walk(ROOT):
        dirs[:] = [d for d in dirs if d not in (".git", ".codex", "build", ".gradle", ".idea")]
        for f in files:
            p = os.path.join(base, f)
            rel = os.path.relpath(p, ROOT).replace(os.sep, "/")
            if ignored(rel, rules): continue
            try: out[rel] = blob_sha(open(p, "rb").read())
            except OSError: pass
    return out

def fetch(rel):
    url = API + "/repos/%s/contents/%s?ref=%s" % (REPO, urllib.parse.quote(rel), BRANCH)
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=H), timeout=60) as r:
            d = json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        if e.code == 404: return None, None
        sys.exit("HTTP %s fetch %s" % (e.code, rel))
    if d.get("encoding") == "base64": return base64.b64decode(d["content"]), d["sha"]
    return base64.b64decode(api("GET", "/repos/%s/git/blobs/%s" % (REPO, d["sha"]))["content"]), d["sha"]

def status():
    r, trunc = remote_tree(); l = local_tree()
    changed = sorted(k for k in r.keys() & l.keys() if r[k] != l[k])
    diff, eol = [], []
    for k in changed:
        remote_bytes, _ = fetch(k)
        local_bytes = open(os.path.join(ROOT, k), "rb").read()
        if remote_bytes is not None and local_bytes.replace(b"\r\n", b"\n") == remote_bytes.replace(b"\r\n", b"\n"):
            eol.append(k)
        else:
            diff.append(k)
    lo = sorted(l.keys() - r.keys()); ro = sorted(r.keys() - l.keys())
    print("REMOTE=%d LOCAL=%d TRUNCATED=%s" % (len(r), len(l), trunc))
    print("DIFF=%d" % len(diff)); [print("  D " + k) for k in diff]
    print("EOL=%d" % len(eol)); [print("  E " + k) for k in eol[:30]]
    print("LOCAL_ONLY=%d" % len(lo)); [print("  L " + k) for k in lo[:30]]
    print("REMOTE_ONLY=%d" % len(ro)); [print("  R " + k) for k in ro[:30]]
    return diff

def push(paths, base, message):
    cur = get_ref()
    if base and cur != base: sys.exit("base mismatch: main=%s expected=%s" % (cur, base))
    tree_sha = get_tree_sha(cur)
    entries = []
    for rel in paths:
        p, rel = safe(rel)
        local = open(p, "rb").read()
        _, old = fetch(rel)
        new = api("POST", "/repos/%s/git/blobs" % REPO, {"content": base64.b64encode(local).decode(), "encoding": "base64"})["sha"]
        if blob_sha(local) != new: sys.exit("blob sha mismatch " + rel)
        print("BLOB %s %s -> %s OK" % (rel, (old or "NEW")[:7], new[:7]))
        entries.append({"path": rel, "mode": "100644", "type": "blob", "sha": new})
    nt = api("POST", "/repos/%s/git/trees" % REPO, {"base_tree": tree_sha, "tree": entries})["sha"]
    c = api("POST", "/repos/%s/git/commits" % REPO, {"message": message, "tree": nt, "parents": [cur]})
    ref = api("PATCH", "/repos/%s/git/refs/heads/%s" % (REPO, BRANCH), {"sha": c["sha"], "force": False})
    print("COMMIT " + c["sha"])
    print("URL https://github.com/%s/commit/%s" % (REPO, c["sha"]))
    print("REF " + ref["object"]["sha"])

def pull(paths):
    for rel in paths:
        p, rel = safe(rel)
        b, _ = fetch(rel)
        if b is None: print("SKIP %s (not on remote)" % rel); continue
        os.makedirs(os.path.dirname(p), exist_ok=True)
        open(p, "wb").write(b)
        print("PULLED %s %d bytes" % (rel, len(b)))

def main():
    a = sys.argv[1:]
    if not a: sys.exit("usage: status|push|pull [--token T] [--base SHA] [--paths a,b] [--message M]")
    act = a[0]; opt = {}; i = 1
    while i < len(a):
        if a[i].startswith("--") and i + 1 < len(a): opt[a[i][2:]] = a[i+1]; i += 2
        else: i += 1
    init(opt.get("token", ""))
    paths = [x for x in opt.get("paths", "").split(",") if x]
    if act == "status": status()
    elif act == "push": push(paths or status(), opt.get("base", ""), opt.get("message", "sync from workspace"))
    elif act == "pull": pull(paths or status())
    else: sys.exit("unknown action " + act)

try:
    main()
except SystemExit:
    raise
except Exception:
    traceback.print_exc()
    sys.exit(1)
