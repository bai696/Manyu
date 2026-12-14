# Yakuyomi translation

Engine source from joyeli/yakuyomi-engine at 883737078aecb92ed796efac571bf066e217b1ab, the submodule pinned by joyeli/Yakuyomi at 582d61bd843b4f13670e3904b75f670ab4dc880d. The translation engine and combined translation-enabled app are GPL-3.0. Existing Apache-2.0 source and notices are retained. The packaged resource manifest includes translation models only.

The arm64 JNI binary was built from inference-core/src/main/cpp using Android NDK r28c (28.2.13676358), CMake 3.22.1 and the NCNN archive supplied by the pinned upstream. To regenerate, configure that directory with Ninja, Android ABI arm64-v8a, Android platform 26, the NDK Android toolchain and ANDROID_STL=c++_static. Copy libyakuyomi_ncnn.so from the build directory to inference-core/src/main/jniLibs/arm64-v8a. Use an SDK or separate toolchain installation with NDK and CMake available. No model weights or credentials are included in the app.

Native build SHA-256: 2e35be95466c1e6de8b381276b2cc5fcb02b9b68038331be89840f62db0cdd46
