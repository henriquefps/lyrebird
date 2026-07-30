The files in this package (`com.k2fsa.sherpa.onnx`) — the Kotlin JNI
wrapper classes — and the native libraries in
`app/src/main/jniLibs/arm64-v8a/` are from the
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) project (k2-fsa),
licensed under the Apache License, Version 2.0:
<https://www.apache.org/licenses/LICENSE-2.0>.

They are used here unmodified, copied from
`kotlin-api-examples/` and a prebuilt Android release archive of
sherpa-onnx, per the project's documented Android integration path (no
Maven Central artifact exists, so this is the supported way to consume it
from a Kotlin app). The package name is preserved as shipped upstream —
JNI native-method resolution is name-based and baked into the compiled
`.so` files, so it can't be changed without recompiling them.

The rest of this app, everything under `dev.hfps.lyrebird`, is licensed
under GPLv3 — see the repository root `LICENSE`.
