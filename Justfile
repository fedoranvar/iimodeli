set shell := ["bash", "-euo", "pipefail", "-c"]

default:
    @just --list

check:
    python3 scripts/check-docs.py
    git diff --check
    git diff --cached --check

gradle-check:
    ./gradlew --no-daemon check

# Explicit inputs; never download weights or install anything implicitly.
poc-build sdk jdk runtime stdlib ort_header clang linker:
    python3 scripts/build-poc.py --sdk '{{sdk}}' --jdk '{{jdk}}' --runtime '{{runtime}}' --stdlib '{{stdlib}}' --ort-header '{{ort_header}}' --clang '{{clang}}' --linker '{{linker}}'

# Production APK, explicit local SDK/R8; no installation.
stage2-build sdk r8:
    python3 scripts/build-stage2.py --sdk '{{sdk}}' --r8 '{{r8}}'

stage2-fixtures sdk r8 runtime libc:
    python3 scripts/build-stage2.py --sdk '{{sdk}}' --r8 '{{r8}}' --runtime '{{runtime}}' --libc '{{libc}}' --fixtures
