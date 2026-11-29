/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */

import org.junit.jupiter.api.Test
import org.moqui.impl.context.UserFacadeImpl

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * The client IP behind an appending proxy (an AWS ALB, nginx's $proxy_add_x_forwarded_for). The proxy adds the address
 * it saw as the LAST X-Forwarded-For entry and keeps whatever the client sent in front of it, so only the right-most
 * entry is the proxy's word; a per-IP limit keyed on the first entry is defeated by a client sending its own header.
 * No framework boot: the header parsing is pure.
 */
class ClientIpTests {
    @Test void aSpoofedFirstEntryIsNotTheClientIp() {
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["198.51.100.66, 203.0.113.7"]))
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["127.0.0.1, 10.0.0.1,198.51.100.66 , 203.0.113.7"]))
    }

    @Test void aSecondHeaderLineIsReadToo() {
        // a client's own X-Forwarded-For line comes first; getHeader() alone would return it
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["198.51.100.66", "203.0.113.7"]))
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["198.51.100.66, 192.0.2.1", "203.0.113.7"]))
    }

    @Test void aSingleValueHeaderReadsAsBefore() {
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["203.0.113.7"]))
        assertEquals("2001:db8::7", UserFacadeImpl.clientIpFromHeader(["2001:db8::7"]))
    }

    @Test void noUsableValueFallsBackToTheConnection() {
        assertNull(UserFacadeImpl.clientIpFromHeader(null))
        assertNull(UserFacadeImpl.clientIpFromHeader([]))
        assertNull(UserFacadeImpl.clientIpFromHeader([""]))
        assertNull(UserFacadeImpl.clientIpFromHeader(["198.51.100.66, "]))
    }

    @Test void aPortIsStrippedAndTheAddressKept() {
        assertEquals("203.0.113.7", UserFacadeImpl.normalizeClientIp("203.0.113.7:443"))
        assertEquals("2001:db8::7", UserFacadeImpl.normalizeClientIp("[2001:db8::7]:443"))
        assertEquals("2001:db8::7", UserFacadeImpl.normalizeClientIp("[2001:db8::7]"))
        assertEquals("2001:db8::7", UserFacadeImpl.normalizeClientIp("2001:db8::7"))
        assertEquals("0:0:0:0:0:0:0:1", UserFacadeImpl.normalizeClientIp("0:0:0:0:0:0:0:1"))
        assertEquals("203.0.113.7", UserFacadeImpl.normalizeClientIp("203.0.113.7"))
        assertNull(UserFacadeImpl.normalizeClientIp(null))
    }
}
