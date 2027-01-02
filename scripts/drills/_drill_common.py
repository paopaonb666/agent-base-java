"""演练脚本共用工具：UTF-8 控制台、JDK21 环境探测。"""

from __future__ import annotations

import os
import pathlib
import shutil
import sys


def configure_console() -> None:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass


def find_jdk21() -> str | None:
    candidates = []
    explicit = os.environ.get("DRILL_JAVA_HOME") or os.environ.get("JAVA_HOME")
    if explicit:
        candidates.append(pathlib.Path(explicit))
    candidates += [
        pathlib.Path("C:/Program Files/Java/jdk-21"),
        pathlib.Path("C:/Program Files/Java/jdk-21.0.3"),
        pathlib.Path("/usr/lib/jvm/java-21-openjdk-amd64"),
        pathlib.Path("/usr/lib/jvm/java-21-openjdk"),
    ]
    for candidate in candidates:
        java = candidate / "bin" / ("java.exe" if os.name == "nt" else "java")
        if java.is_file():
            try:
                import subprocess
                out = subprocess.run([str(java), "-version"], capture_output=True, text=True,
                                     timeout=10).stderr
                if "21." in out or " 21" in out:
                    return str(candidate)
            except Exception:
                continue
    return None


def configure_java_env(env: dict[str, str]) -> dict[str, str]:
    jdk = find_jdk21()
    if jdk:
        env["JAVA_HOME"] = jdk
        bin_dir = str(pathlib.Path(jdk) / "bin")
        env["PATH"] = bin_dir + os.pathsep + env.get("PATH", "")
    return env


def find_git_bash() -> str:
    for candidate in (
        pathlib.Path("C:/Program Files/Git/bin/bash.exe"),
        pathlib.Path("C:/Program Files/Git/usr/bin/bash.exe"),
    ):
        if candidate.is_file():
            return str(candidate)
    return shutil.which("bash") or "bash"
