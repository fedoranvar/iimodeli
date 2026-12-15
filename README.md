# AI Models

[Русский](README.ru.md)

AI Models is a Kotlin catalog, download manager and Android SDK for local model files. The Android app browses and installs model packages. Model inference runs in each client application.

- Browse installed packages or search Hugging Face and select individual files or a supported bundle.
- Download and verify files, store immutable blobs by content, and reuse them across packages.
- Use the SDK in Standalone storage or read compatible shared files through Android read-only file descriptors.

The discovery and packaging code recognizes formats including ONNX, GGUF, Safetensors and LiteRT. Format detection and package installation do not establish compatibility with a specific inference runtime. Check the source model license at installation.

## Quick start and development

Use JDK 21, the pinned Gradle wrapper and Android SDK API 37 for Android builds. The GUI has Android 10 as its minimum. On NixOS enter `nix develop` and launch `nu` inside it. To try the catalog and download layer with test fixtures:

```nu
./gradlew --no-daemon :core:build :core:lint
```

For GUI development, use `python3 scripts/build-app.py --sdk /path/to/android-sdk` with the SDK and its API 37 platform and Build Tools 36.0.0 installed. Open the resulting development APK on a test device, select the catalog, and inspect a public model and its files. Select packages only for a client runtime that supports them.

## License

The app and SDK are licensed under [Apache-2.0](LICENSE). Model weights and datasets are downloaded separately from their sources and use their own terms.
