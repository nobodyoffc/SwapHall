package org.freecash.swaphall;

import org.junit.jupiter.api.Test;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/** Offline. The FCH sources are pinned by the SID and peer their owner published. */
class FapiPinTest {
    private static final String NICE = "0093f09ad32743bd9df1d89718d42b43e335b52166755690b56ee5d45050a1da";
    private static final String FAST = "65c475ac49f3e69587da1bac4ba196c0aa7be99a8684a790505b92169beec9b3";

    @Test void onlyPinnedHostsWithTheirPublishedIdentity() throws Exception {
        var nice = ReadSession.pin("fudp://fapi.freecash.org:8500");
        var fast = ReadSession.pin("fudp://fapi.cid.cash:8500");
        ReadSession.requireIdentity(nice, NICE, "FEvXvcmX9rrkGVkqPJeQ3zVLQYnvtnfapi");
        ReadSession.requireIdentity(fast, FAST, "FPYoNSZLRfoVEEamoTeMJNMJk82hDjfapi");
        // Swapped servers, a changed SID, a changed peer, an unknown host or port.
        assertThrows(IOException.class, () -> ReadSession.requireIdentity(nice, FAST, "FPYoNSZLRfoVEEamoTeMJNMJk82hDjfapi"));
        assertThrows(IOException.class, () -> ReadSession.requireIdentity(nice, NICE, "FPYoNSZLRfoVEEamoTeMJNMJk82hDjfapi"));
        assertThrows(IOException.class, () -> ReadSession.requireIdentity(fast, NICE, "FPYoNSZLRfoVEEamoTeMJNMJk82hDjfapi"));
        assertThrows(IOException.class, () -> ReadSession.pin("fudp://fapi.example.org:8500"));
        assertThrows(IOException.class, () -> ReadSession.pin("fudp://fapi.cid.cash:8501"));
        assertThrows(IOException.class, () -> ReadSession.pin("http://fapi.cid.cash:8500"));
    }
}
