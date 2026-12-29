package com.sneakyav.client.relief;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class CharTableTest {
    @Test
    void holdsWhatAMapWouldInAnyOrder() {
        Random random = new Random(7);
        for (int round = 0; round < 500; round++) {
            CharTable table = new CharTable();
            TreeMap<Integer, Object> all = new TreeMap<>();
            for (int i = random.nextInt(20); i >= 0; i--) {
                int character = random.nextInt(random.nextBoolean() ? 700 : 0x110000);
                Object value = random.nextInt(9) == 0 ? null : i;
                Object before = value == null ? all.remove(character) : all.put(character, value);
                assertEquals(before, table.put(character, value));
            }
            TreeMap<Integer, Object> out = new TreeMap<>();
            int[] last = {-1};
            table.forEach((character, value) -> {
                assertTrue(character > last[0], "in order");
                last[0] = character;
                out.put(character, value);
            });
            assertEquals(all, out);
            for (int i = 0; i < 300; i++) {
                int character = random.nextInt(0x110000);
                assertEquals(all.get(character), table.get(character));
            }
            table.clear();
            table.forEach((character, value) -> fail());
            table.put(5, "after");
            assertEquals("after", table.get(5));
        }
    }

    @Test
    void hasRoomOnlyForWhatItHolds() {
        CharTable table = new CharTable();
        assertEquals(0, table.width());
        table.put(0xE001, "a");
        table.put(0xE0FF, "b");
        assertEquals(1, table.width());
        table.put(0xE200, "c");
        assertEquals(3, table.width());
        assertNull(table.get(0xE100));
        assertNull(table.get(-1));
        assertNull(table.get(0x20));
        assertNull(table.get(0xF0000));
    }
}
