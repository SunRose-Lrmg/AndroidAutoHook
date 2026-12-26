package de.robv.android.xposed.callbacks;

public abstract class XCallback implements Comparable<XCallback> {
    @Override
    public int compareTo(XCallback other) {
        return 0;
    }

    public static abstract class Param {
        public final Object[] callbacks = null;
    }
}
