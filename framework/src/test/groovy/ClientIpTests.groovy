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

import spock.lang.Specification
import org.moqui.impl.context.UserFacadeImpl
import org.moqui.impl.util.MoquiShiroRealm
import org.moqui.util.WebUtilities

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * The client IP behind an appending proxy (an AWS ALB, nginx's $proxy_add_x_forwarded_for). The proxy adds the address
 * it saw as the LAST X-Forwarded-For entry and keeps whatever the client sent in front of it, so only the right-most
 * entry is the proxy's word; a per-IP limit keyed on the first entry is defeated by a client sending its own header.
 * No framework boot: the header parsing is pure. Spock, like the rest of MoquiSuite: the framework has no JUnit Jupiter
 * engine, so a plain @Test class here is never run.
 */
class ClientIpTests extends Specification {
    def "aSpoofedFirstEntryIsNotTheClientIp"() {
        setup:
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["198.51.100.66, 203.0.113.7"]))
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["127.0.0.1, 10.0.0.1,198.51.100.66 , 203.0.113.7"]))
    }

    def "aSecondHeaderLineIsReadToo"() {
        setup:
        // a client's own X-Forwarded-For line comes first; getHeader() alone would return it
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["198.51.100.66", "203.0.113.7"]))
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["198.51.100.66, 192.0.2.1", "203.0.113.7"]))
    }

    def "aSingleValueHeaderReadsAsBefore"() {
        setup:
        assertEquals("203.0.113.7", UserFacadeImpl.clientIpFromHeader(["203.0.113.7"]))
        assertEquals("2001:db8::7", UserFacadeImpl.clientIpFromHeader(["2001:db8::7"]))
    }

    def "noUsableValueFallsBackToTheConnection"() {
        setup:
        assertNull(UserFacadeImpl.clientIpFromHeader(null))
        assertNull(UserFacadeImpl.clientIpFromHeader([]))
        assertNull(UserFacadeImpl.clientIpFromHeader([""]))
        assertNull(UserFacadeImpl.clientIpFromHeader(["198.51.100.66, "]))
    }

    /** Only an IP literal is ever parsed: a name (bracketed or not) would be looked up in DNS, so whoever controls that name
     *  would choose the address ipAllowed sees, and every such request would send a lookup out. It stays as given. */
    def "aNameIsNeverResolvedToAnAddress"() {
        setup:
        ["[localhost]", "[localhost]:443", "[deadbeef]", "[127.0.0.1.nip.io]"].each {
            String canon = WebUtilities.canonicalizeClientIp(it)
            assertNotEquals("127.0.0.1", canon, it)
            assertNotEquals("0:0:0:0:0:0:0:1", canon, it)
            assertNotNull(MoquiShiroRealm.ipAllowedRefusal(["127.0.0.1", "::1"], canon, true), it)
        }
        assertFalse(WebUtilities.ipMatches("::1", "localhost:x"), "ipv6Equal resolves no name either")
        // an address with segments past the pattern's four is no IPv4 address
        assertFalse(WebUtilities.ipMatches("127.0.0.1", "127.0.0.1.nip.io"))
        assertFalse(WebUtilities.ipMatches("10.1.*", "10.1.2.3.4"))
        assertTrue(WebUtilities.ipMatches("10.1.*", "10.1.2.3"))
        // literals still canonicalize
        assertEquals("10.1.2.3", WebUtilities.canonicalizeClientIp("[::ffff:10.1.2.3]:443"))
        assertEquals("2001:db8:0:0:0:0:0:7", WebUtilities.canonicalizeClientIp("[2001:db8::7]"))
        assertEquals("203.0.113.7", WebUtilities.canonicalizeClientIp("203.0.113.7:443"))
    }

    /** ipAllowed matching is upstream's WebUtilities.ipMatches (IPv6 exact after canonicalizeClientIp); the fork keeps only
     *  the refusal of a web login with no client IP, which upstream lets through with a warning. */
    def "ipAllowedRefusesWhatItCannotMatch"() {
        setup:
        assertNull(MoquiShiroRealm.ipAllowedRefusal([], "2001:db8::7", true), "no ipAllowed: nothing changes")
        assertNull(MoquiShiroRealm.ipAllowedRefusal([], null, true))
        assertNotNull(MoquiShiroRealm.ipAllowedRefusal(["10.1.*"], "2001:db8::7", true), "IPv6 not in an IPv4 list: refused")
        assertNull(MoquiShiroRealm.ipAllowedRefusal(["2001:db8::7"], "2001:db8::7", true), "IPv6 listed exactly: allowed")
        assertNull(MoquiShiroRealm.ipAllowedRefusal(["10.1.*", "*"], "2001:db8::7", true), "a pattern allowing everyone allows IPv6")
        assertNotNull(MoquiShiroRealm.ipAllowedRefusal(["10.1.*"], null, true), "a web login with no client IP: refused")
        assertNull(MoquiShiroRealm.ipAllowedRefusal(["10.1.*"], null, false), "no web request (a job): passes as before")
        assertNull(MoquiShiroRealm.ipAllowedRefusal(["10.1.*"], WebUtilities.canonicalizeClientIp("::ffff:10.1.2.3"), true))
        assertNull(MoquiShiroRealm.ipAllowedRefusal(["192.168.0.1, 10.1.*"], "10.1.2.3", true))
        assertNotNull(MoquiShiroRealm.ipAllowedRefusal(["10.1.*"], "10.2.0.1", true))
    }
}
