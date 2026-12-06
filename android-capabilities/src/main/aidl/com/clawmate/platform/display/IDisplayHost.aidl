package com.clawmate.platform.display;

import android.content.Intent;
import android.view.Surface;

interface IDisplayHost {
    int open(in Intent target);
    oneway void close(int displayId);
    boolean pressKey(int displayId, int keyCode);
    int openWithSurface(in Intent target, in Surface surface, int width, int height, int dpi);
    boolean relaunch(int displayId, String packageName);
    boolean reopenLink(int displayId);
    boolean selectEditorText(int displayId);
    boolean seekListBoundary(int displayId, boolean last);
    boolean touch(int displayId, int x1, int y1, int x2, int y2, int durationMs);
    @nullable String observedActivity(int displayId);
    boolean touchVerified(int displayId, String activity, int x1, int y1, int x2, int y2, int durationMs);
    boolean typeAsciiVerified(int displayId, String activity, String value);
    boolean pressKeyVerified(int displayId, String activity, int keyCode);
    boolean selectEditorTextVerified(int displayId, String activity);
    boolean seekListBoundaryVerified(int displayId, String activity, boolean last);
}
