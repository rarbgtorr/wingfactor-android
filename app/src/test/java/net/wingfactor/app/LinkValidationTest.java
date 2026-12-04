package net.wingfactor.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class LinkValidationTest {
    private static final String ROOM = "12345678-1234-1234-1234-123456789000";
    private static final String KEY = "example-private-link-key";

    @Test public void memberKeyBelongsToExactHttpsSupportRoute() {
        assertEquals(KEY, ChatScreens.memberKey("https://wingfactor.net/support/c/" + ROOM + "#key=" + KEY));
        assertEquals("", ChatScreens.memberKey("http://wingfactor.net/support/c/" + ROOM + "#key=" + KEY));
        assertEquals("", ChatScreens.memberKey("https://wingfactor.net.example.org/support/c/" + ROOM + "#key=" + KEY));
        assertEquals("", ChatScreens.memberKey("https://wingfactor.net@unexpected.example/support/c/" + ROOM + "#key=" + KEY));
        assertEquals("", ChatScreens.memberKey("https://wingfactor.net/support/c/" + ROOM + "?key=" + KEY));
    }

    @Test public void onlySignedStoragePathsAreOpenedForAttachments() {
        assertTrue(Api.signedAddress("https://abcdefghijklmnopqrst.supabase.co/storage/v1/object/sign/bucket/file?token=test"));
        assertFalse(Api.signedAddress("https://abcdefghijklmnopqrst.supabase.co:444/storage/v1/object/sign/bucket/file"));
        assertFalse(Api.signedAddress("https://abcdefghijklmnopqrst.supabase.co.evil.test/storage/v1/object/sign/file"));
        assertFalse(Api.signedAddress("https://abcdefghijklmnopqrst.supabase.co/functions/v1/other"));
    }
}
