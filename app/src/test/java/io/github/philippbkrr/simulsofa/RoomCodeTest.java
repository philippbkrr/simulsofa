package io.github.philippbkrr.simulsofa;

import static org.junit.Assert.*;

import org.junit.Test;

public class RoomCodeTest {
    @Test public void generatedCodesAreValidAndDiffer() {
        String a = RoomCode.generate(), b = RoomCode.generate();
        assertNotNull(RoomCode.normalize(a));
        assertNotEquals(a, b);
    }

    @Test public void guessableNamesAreRejected() {
        assertNull(RoomCode.normalize("wohnzimmer-test"));
        assertNull(RoomCode.normalize("test"));
        assertNull(RoomCode.normalize(""));
        assertNull(RoomCode.normalize(null));
        assertNull(RoomCode.normalize("abcde-fgh1l"));
    }

    @Test public void inputIsForgiving() {
        assertEquals("abcdefgh23", RoomCode.normalize(" ABCDE fgh23 "));
    }

    /** Derselbe Vektor steht in relay/tests/test_relay.py. */
    @Test public void sameResultAsPython() throws Exception {
        RoomCode r = RoomCode.derive("abcde-fgh23");
        assertEquals("2b2f5ec12cffd9c774bb05cbf17151aa", r.roomId);
        assertEquals("48421ed80d1236fd", r.titleTag("Big Buck Bunny"));
        assertEquals("", r.titleTag(""));
    }

    @Test public void titleTagDependsOnRoom() throws Exception {
        assertNotEquals(RoomCode.derive("abcde-fgh23").titleTag("Film"), RoomCode.derive("abcde-fgh24").titleTag("Film"));
    }

    @Test public void serverAddress() {
        assertEquals("wss://relay.example/ws", RoomCode.normalizeServer("relay.example", false));
        assertEquals("wss://relay.example:8443/x", RoomCode.normalizeServer("wss://relay.example:8443/x", false));
        assertNull(RoomCode.normalizeServer("ws://relay.example", false));
        assertEquals("ws://10.0.2.2:8080/ws", RoomCode.normalizeServer("ws://10.0.2.2:8080", true));
        assertNull(RoomCode.normalizeServer("", true));
        assertNull(RoomCode.normalizeServer("http://relay.example", true));
    }
}
