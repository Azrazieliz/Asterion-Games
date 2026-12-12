package com.asterion.control;

public final class NativeControlKernel {
    static {
        System.loadLibrary("asterion_accel");
        System.loadLibrary("control_intelligence");
    }

    private NativeControlKernel() {}
    public static native String invoke(String request);
}
