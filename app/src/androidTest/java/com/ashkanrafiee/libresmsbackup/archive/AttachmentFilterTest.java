package com.ashkanrafiee.libresmsbackup.archive;

import junit.framework.TestCase;

public class AttachmentFilterTest extends TestCase {
    public void testCategoriesAreIndependent() {
        for (int mask = 0; mask <= AttachmentFilter.ALL; mask++) {
            assertEquals((mask & 1) != 0, AttachmentFilter.includes(mask, " IMAGE/gif "));
            assertEquals((mask & 2) != 0, AttachmentFilter.includes(mask, "video/mp4; codecs=avc1"));
            assertEquals((mask & 4) != 0, AttachmentFilter.includes(mask, "audio/amr"));
            for (String other : new String[]{null, "", "application/pdf", "text/vcard", "image"}) {
                assertEquals((mask & 8) != 0, AttachmentFilter.includes(mask, other));
            }
        }
    }
}
