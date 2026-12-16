package com.android.systemui.net;

import org.junit.Test;
import java.io.IOException;
import static org.junit.Assert.*;

public class NetPrivacyTest {
    @Test public void resultTextNeverIncludesRequestOrExceptionUrl() {
        String url = "https://example.invalid/feed?auth=private";
        IOException error = new IOException(url);
        Object[] results = {
                new Net.Result(-1, null, null, url, error, null),
                new Net.DownloadResult(-1, 0L, "", url, error, null)
        };
        for (Object result : results) {
            assertFalse(result.toString().contains("private"));
            assertTrue(result.toString().contains("IOException"));
        }
    }
}
