package chat.dclaze.tether.browser;

import android.test.AndroidTestCase;

@SuppressWarnings("deprecation")
public final class BrokerDeadlineTest extends AndroidTestCase {
    public void testPhoneSkewHasBoundedGrace() {
        long now = 2_000_000;
        assertTrue(BrokerDeadline.liveAt(now - 6_000, now));
        assertTrue(BrokerDeadline.liveAt(now - 29_999, now));
        assertFalse(BrokerDeadline.liveAt(now - 30_000, now));
        assertFalse(BrokerDeadline.liveAt(0, now));
        assertTrue(BrokerDeadline.plausible(now + 635_000, now, 605_000));
        assertFalse(BrokerDeadline.plausible(now + 635_001, now, 605_000));
        assertEquals(now + 30_000, BrokerDeadline.localDeadline(now));
    }
}
