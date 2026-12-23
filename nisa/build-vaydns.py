#!/usr/bin/env python3
"""Bangun libdnstt.so (vaydns-client + patch NISA) untuk Android.

Sumber patch tunggal: step di .github/workflows/build-dnstt-client.yml.
Pakai: build-vaydns.py OUTDIR ABI [ABI...]   (arm64-v8a, armeabi-v7a, x86_64)
armeabi-v7a dan x86_64 butuh NDK_HOME (external linking).
"""
import hashlib, os, pathlib, subprocess, sys, tempfile
import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent
WF = ROOT / ".github/workflows/build-dnstt-client.yml"
ABIS = {
    "arm64-v8a": ("arm64", None),
    "armeabi-v7a": ("arm", "armv7a-linux-androideabi24-clang"),
    "x86_64": ("amd64", "x86_64-linux-android24-clang"),
}

out = pathlib.Path(sys.argv[1]).resolve()
abis = sys.argv[2:]
work = pathlib.Path(tempfile.mkdtemp(prefix="vaydns-"))
src = work / "vaydns"

for step in yaml.safe_load(WF.read_text())["jobs"]["build"]["steps"]:
    name = step.get("name", "")
    if "run" not in step or name.startswith("Kompilasi"):
        continue
    print("==", name, flush=True)
    cwd = work / step.get("working-directory", ".")
    subprocess.run(["bash", "-euo", "pipefail", "-c", step["run"]], cwd=cwd, check=True)

rev = subprocess.check_output(["git", "-C", str(src), "rev-parse", "HEAD"], text=True).strip()
sums = [f"# vaydns {rev} + patch build-dnstt-client.yml"]
for abi in abis:
    arch, cc = ABIS[abi]
    env = dict(os.environ, GOOS="android", GOARCH=arch, CGO_ENABLED="0")
    if arch == "arm":
        env["GOARM"] = "7"
    if cc:
        env["CGO_ENABLED"] = "1"
        env["CC"] = f"{os.environ['NDK_HOME']}/toolchains/llvm/prebuilt/linux-x86_64/bin/{cc}"
    target = out / abi / "libdnstt.so"
    target.parent.mkdir(parents=True, exist_ok=True)
    mod = ["-mod=vendor"] if (src / "vendor").is_dir() else []
    subprocess.run(["go", "build", *mod, "-buildmode=pie", "-trimpath", "-ldflags=-s -w",
                    "-o", str(target), "./vaydns-client"], cwd=src, env=env, check=True)
    sums.append(f"{hashlib.sha256(target.read_bytes()).hexdigest()}  {abi}/libdnstt.so")
(out / "libdnstt.sha256").write_text("\n".join(sums) + "\n")
print("\n".join(sums))
