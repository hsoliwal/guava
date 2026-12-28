/*
 * Copyright 2026 Hitesh Soliwal and contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.m3.collections;

import static org.junit.Assert.*;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.RandomAccess;
import org.junit.Test;

public final class M3IndexedListSnapshotReverseTest {
    private static void refuse(Runnable operation) {
        try {
            operation.run();
            fail("immutable mutation returned");
        } catch (UnsupportedOperationException expected) {
            // Read-only snapshots refuse writes before checking or invoking inputs.
        }
    }

    private static void refuseWrites(List<Integer> values) {
        refuse(() -> values.removeAll(List.of()));
        refuse(() -> values.retainAll(values));
        refuse(() -> values.addAll(List.of()));
        refuse(() -> values.addAll(-1, List.of()));
        refuse(() -> values.remove(-1));
        refuse(() -> values.set(-1, 42));
        refuse(() -> values.remove((Object) 9999));
        refuse(() -> values.clear());
        refuse(() -> values.addFirst(1));
        refuse(() -> values.addLast(1));
        refuse(() -> values.removeFirst());
        refuse(() -> values.removeLast());
        refuse(() -> values.removeIf(v -> { throw new AssertionError("predicate called"); }));
        refuse(() -> values.replaceAll(v -> { throw new AssertionError("operator called"); }));
        refuse(() -> values.sort((x, y) -> { throw new AssertionError("comparator called"); }));
    }

    private static <E> M3IndexedListSnapshot<E> projection(List<E> view) {
        assertTrue("reverse lost physical-index projection", view instanceof M3IndexedListSnapshot<?>);
        return (M3IndexedListSnapshot<E>) view;
    }

    private static Object field(M3IndexedListSnapshot<?> source, String name) throws Exception {
        Field f = M3IndexedListSnapshot.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(source);
    }

    @Test public void endpointWriteRefusalEvenOnEmpty() {
        refuseWrites(M3IndexedListSnapshot.copyOf(new Integer[0]));
    }

    @Test public void reversalAndNestedSlicesRefuseNoopAndInvalidWrites() {
        for (Integer[] data : new Integer[][] {{}, {1}, {2, 3, 4, 5}}) {
            List<Integer> view = M3IndexedListSnapshot.copyOf(data).reversed();
            refuseWrites(view);
            refuseWrites(view.subList(0, view.size()));
            refuseWrites(view.subList(0, 0));
        }
    }

    @Test public void reverseTwiceReturnsExactOwnerAndPreservesRandomAccess() {
        for (Integer[] data : new Integer[][] {{}, {1}, {1,2,3,4}}) {
            var source = M3IndexedListSnapshot.copyOf(data);
            List<Integer> view = source.reversed();
            assertSame(source, view.reversed());
            assertTrue(view instanceof RandomAccess);
            var expected = new ArrayList<>(Arrays.asList(data));
            Collections.reverse(expected);
            assertEquals(expected, view);
            assertArrayEquals(expected.toArray(), view.toArray());
        }
    }

    @Test public void reverseSharesDirectoryAndCanonicalPayloadAndMembership() throws Exception {
        var source = M3IndexedListSnapshot.copyOf(new Integer[] {4, 3, null, 4, 5}).slice(1, 3);
        source.physicalMaskCopy();
        var view = projection(source.reversed());
        assertSame(field(source, "positions"), field(view, "positions"));
        assertSame(field(source, "values"), field(view, "values"));
        assertSame(field(source, "physicalMembership"), field(view, "physicalMembership"));
        assertArrayEquals(new int[] {3, 2, 1}, view.physicalIndices());
        int[] mutated = view.physicalIndices();
        mutated[0] = 0;
        assertArrayEquals(new int[] {3, 2, 1}, view.physicalIndices());
        assertEquals(source.physicalMaskCopy(), view.physicalMaskCopy());
        BitSet mask = view.physicalMaskCopy();
        mask.clear();
        assertEquals(source.physicalMaskCopy(), view.physicalMaskCopy());
        var nested = projection(view.slice(1, 2).reversed());
        assertArrayEquals(new int[] {1,2}, nested.physicalIndices());
        assertSame(field(source, "positions"), field(nested, "positions"));
    }

    @Test public void allPassReversedWindowsPreserveOrderAndReuseExactDirectory() throws Exception {
        var source = M3IndexedListSnapshot.copyOf(new Integer[]{3, 2, 2, 1});
        var reverse = projection(source.reversed());
        var all = reverse.filtered(v -> true);
        assertSame(field(reverse, "positions"), field(all, "positions"));
        assertEquals(reverse, all);
        assertArrayEquals(new int[] {3,2,1,0}, all.physicalIndices());
        var sliced = reverse.slice(1,2);
        var same = sliced.filtered(v -> true);
        assertEquals(sliced,same);
        assertEquals(2,((int[]) field(same,"positions")).length);
        assertNotSame(field(sliced,"positions"),field(same,"positions"));
    }

    @Test public void composedReverseFilterSortAndNativeSelectionRetainOccurrenceCoordinates() {
        Random r = new Random(0x9e3779b9L);
        Comparator<Integer> comparator = Comparator.nullsFirst(Comparator.naturalOrder());
        for (int round = 0; round < 1024; round++) {
            int n = r.nextInt(130);
            Integer[] data = new Integer[n];
            for (int i = 0; i < n; i++) data[i] = i % 7 == 0 ? null : r.nextInt(13) - 6;
            var source = M3IndexedListSnapshot.copyOf(data);
            int first = r.nextInt(n+1), end = first + r.nextInt(n-first+1);
            source = source.slice(first,end-first);
            if ((round & 1) != 0) source = source.sorted(comparator);
            var positions = new ArrayList<Integer>();
            for (int p : source.physicalIndices()) positions.add(p);
            var reverse = projection(source.reversed());
            Collections.reverse(positions);
            int lo = r.nextInt(positions.size()+1), hi = lo+r.nextInt(positions.size()-lo+1);
            var nested = reverse.slice(lo,hi-lo);
            positions = new ArrayList<>(positions.subList(lo,hi));
            if ((round&2)!=0) {
                nested = projection(nested.reversed());
                Collections.reverse(positions);
            }
            var visited = new ArrayList<Integer>();
            var selected = nested.filtered(v -> { visited.add(v); return v==null || (v&1)==0; });
            assertEquals(nested,visited);
            positions.removeIf(p -> data[p]!=null && (data[p]&1)!=0);
            assertArrayEquals(positions.stream().mapToInt(Integer::intValue).toArray(),selected.physicalIndices());
            var nativeMode = M3IndexMaskCompactor.nativeAvailable();
            if (nativeMode) {
                var calls = new ArrayList<Integer>();
                var viaNative=nested.filtered(v -> { calls.add(v);return v==null || (v&1)==0; },
                        M3IndexMaskCompactor.Backend.NATIVE_REQUIRED);
                assertEquals(nested,calls);
                assertEquals(selected,viaNative);
                assertArrayEquals(selected.physicalIndices(),viaNative.physicalIndices());
            } else {
                refuseNative(nested);
            }
            positions.sort(Comparator.comparing(p -> data[p],comparator));
            var sorted = selected.sorted(comparator);
            assertArrayEquals(positions.stream().mapToInt(Integer::intValue).toArray(),sorted.physicalIndices());
            for (int i=0;i<positions.size();i++) assertSame(data[positions.get(i)],sorted.get(i));
        }
    }

    private static void refuseNative(M3IndexedListSnapshot<Integer> nested) {
        try {
            nested.filtered(v -> { throw new AssertionError("predicate ran before native gate"); },
                M3IndexMaskCompactor.Backend.NATIVE_REQUIRED);
            fail("missing native library silently fell back");
        } catch (UnsatisfiedLinkError expected) {
            assertEquals("m3_collections_mask JNI library unavailable",expected.getMessage());
        }
    }
}
