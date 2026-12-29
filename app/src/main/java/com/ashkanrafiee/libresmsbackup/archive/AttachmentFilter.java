package com.ashkanrafiee.libresmsbackup.archive;

/** Stable bits shared by preferences, archive metadata and retention filenames. */
public final class AttachmentFilter {
    public static final int IMAGES = 1, VIDEOS = 2, AUDIO = 4, OTHER = 8;
    public static final int ALL = IMAGES | VIDEOS | AUDIO | OTHER;

    private AttachmentFilter() {}

    public static String mmsType(String type) {
        if (type == null) return "";
        int end = type.indexOf(';');
        return (end < 0 ? type : type.substring(0, end)).trim();
    }

    public static boolean isMessageText(String type, String disposition) {
        return ("text/plain".equalsIgnoreCase(type) || "text/html".equalsIgnoreCase(type))
                && !"attachment".equalsIgnoreCase(mmsType(disposition));
    }

    public static boolean isPresentation(String type, String disposition) {
        return "application/smil".equalsIgnoreCase(type) && !"attachment".equalsIgnoreCase(mmsType(disposition));
    }

    public static boolean includes(int mask, String mime) {
        if (mask == ALL) return true;
        String type = mime == null ? "" : mime.trim();
        int category = type.regionMatches(true, 0, "image/", 0, 6) ? IMAGES
                : type.regionMatches(true, 0, "video/", 0, 6) ? VIDEOS
                : type.regionMatches(true, 0, "audio/", 0, 6) ? AUDIO : OTHER;
        return (mask & category) != 0;
    }
}
