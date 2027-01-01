/*
 * Copyright (C) 2007 The Guava Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

// M3 array-storage adaptation; provenance: m3/array-storage-20261019/CONTRACT.md
package com.google.common.collect;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.CollectPreconditions.checkNonnegative;
import static com.google.common.collect.CollectPreconditions.checkRemove;
import static com.google.common.collect.Hashing.smearedHash;
import static com.google.common.collect.NullnessCasts.uncheckedCastNullableTToT;

import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.concurrent.LazyInit;
import com.google.j2objc.annotations.RetainedWith;
import com.google.common.annotations.GwtCompatible;
import com.google.common.annotations.GwtIncompatible;
import com.google.common.annotations.J2ktIncompatible;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps.IteratorBasedAbstractMap;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * A {@link BiMap} backed by two hash tables. This implementation allows null keys and values. A
 * {@code HashBiMap} and its inverse are both serializable.
 *
 * <p>This implementation guarantees insertion-based iteration order of its keys.
 *
 * <p>See the Guava User Guide article on <a href=
 * "https://github.com/google/guava/wiki/NewCollectionTypesExplained#bimap">{@code BiMap} </a>.
 *
 * @author Louis Wasserman
 * @author Mike Bostock
 * @since 2.0
 */
@GwtCompatible
public final class HashBiMap<K extends @Nullable Object, V extends @Nullable Object>
    extends IteratorBasedAbstractMap<K, V> implements BiMap<K, V>, Serializable {

  /** Returns a new, empty {@code HashBiMap} with the default initial capacity (16). */
  public static <K extends @Nullable Object, V extends @Nullable Object> HashBiMap<K, V> create() {
    return create(16);
  }

  /**
   * Constructs a new, empty bimap with the specified expected size.
   *
   * @param expectedSize the expected number of entries
   * @throws IllegalArgumentException if the specified expected size is negative
   */
  public static <K extends @Nullable Object, V extends @Nullable Object> HashBiMap<K, V> create(
      int expectedSize) {
    return new HashBiMap<>(expectedSize);
  }

  /**
   * Constructs a new bimap containing initial values from {@code map}. The bimap is created with an
   * initial capacity sufficient to hold the mappings in the specified map.
   */
  public static <K extends @Nullable Object, V extends @Nullable Object> HashBiMap<K, V> create(
      Map<? extends K, ? extends V> map) {
    HashBiMap<K, V> bimap = create(map.size());
    bimap.putAll(map);
    return bimap;
  }

  private static final int ABSENT = -1;
  private static final int ENDPOINT = -2;
  // Replacing a mapping counts as removing it and inserting its replacement.
  private static final int REPLACEMENT_MOD_COUNT = 2;

  /**
   * Maximum allowed false positive probability of detecting a hash flooding attack given random
   * input.
   */
  @VisibleForTesting static final double HASH_FLOODING_FPP = 0.001;

  /**
   * Maximum allowed length of a hash table bucket before the entry indexes fall back to
   * j.u.HashMap-based lookup tables. Experimentally determined (upstream 7cd44b350).
   */
  private static final int MAX_HASH_BUCKET_LENGTH = 9;

  /**
   * Hash-flooding fallback: entry indexes by key and by value. While present, the bucket arrays are
   * unused and every lookup, insertion, removal and slot move goes through these maps.
   */
  //FLLDCIM: HPCPOP — cold path; entered only when a bucket reaches MAX_HASH_BUCKET_LENGTH
  static final class FloodedTables<K extends @Nullable Object, V extends @Nullable Object> {
    final Map<K, Integer> kToV;
    final Map<V, Integer> vToK;

    FloodedTables(int tableSize) {
      this.kToV = new HashMap<>(tableSize, 1.0f);
      this.vToK = new HashMap<>(tableSize, 1.0f);
    }
  }

  private transient @Nullable FloodedTables<K, V> floodedTables;

  /** Maps an "entry" to the key of that entry. */
  private transient @Nullable K[] keys;

  /** Maps an "entry" to the value of that entry. */
  private transient @Nullable V[] values;

  /**
   * Maps an "entry" to the stamp of its current mapping. A mapping gets a fresh stamp when it is
   * inserted and whenever its key or value is replaced, and keeps it when its slot moves. An API
   * entry is still in the map only while the slot of its key carries the stamp it captured, which
   * is what the node identity check {@code seekByKey(node.key) == node} decides upstream.
   */
  private transient int[] stamps;

  /** The stamp of the next inserted or replaced mapping. */
  private transient int nextStamp;

  private transient int size;
  private transient int modCount;

  /** Maps a bucket to the "entry" of its first element. */
  private transient int[] hashTableKToV;

  /** Maps a bucket to the "entry" of its first element. */
  private transient int[] hashTableVToK;

  /** Maps an "entry" to the "entry" that follows it in its bucket. */
  private transient int[] nextInBucketKToV;

  /** Maps an "entry" to the "entry" that follows it in its bucket. */
  private transient int[] nextInBucketVToK;

  /** The "entry" of the first element in insertion order. */
  private transient int firstInInsertionOrder;

  /** The "entry" of the last element in insertion order. */
  private transient int lastInInsertionOrder;

  /** Maps an "entry" to the "entry" that precedes it in insertion order. */
  private transient int[] prevInInsertionOrder;

  /** Maps an "entry" to the "entry" that follows it in insertion order. */
  private transient int[] nextInInsertionOrder;

  private HashBiMap(int expectedSize) {
    init(expectedSize);
  }

  @SuppressWarnings("unchecked")
  void init(int expectedSize) {
    checkNonnegative(expectedSize, "expectedSize");
    int tableSize = Hashing.closedTableSize(expectedSize, 1.0);
    size = 0;

    keys = (K[]) new Object[expectedSize];
    values = (V[]) new Object[expectedSize];
    stamps = new int[expectedSize];

    hashTableKToV = createFilledWithAbsent(tableSize);
    hashTableVToK = createFilledWithAbsent(tableSize);
    nextInBucketKToV = createFilledWithAbsent(expectedSize);
    nextInBucketVToK = createFilledWithAbsent(expectedSize);

    firstInInsertionOrder = ENDPOINT;
    lastInInsertionOrder = ENDPOINT;

    prevInInsertionOrder = createFilledWithAbsent(expectedSize);
    nextInInsertionOrder = createFilledWithAbsent(expectedSize);
    floodedTables = null;
  }

  @VisibleForTesting
  boolean isUsingHashFloodingResistance() {
    return floodedTables != null;
  }

  /**
   * Switches every entry's key and value index to {@link FloodedTables}. Must be called only while
   * each entry in {@code [0, size)} is present in both bucket tables (no insertion half-done).
   */
  @VisibleForTesting
  @CanIgnoreReturnValue
  FloodedTables<K, V> convertToHashFloodingResistantImplementation() {
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      return tables;
    }
    tables = new FloodedTables<>(hashTableKToV.length);
    for (int entry = 0; entry < size; entry++) {
      tables.kToV.put(keys[entry], entry);
      tables.vToK.put(values[entry], entry);
    }
    Arrays.fill(hashTableKToV, ABSENT);
    Arrays.fill(hashTableVToK, ABSENT);
    Arrays.fill(nextInBucketKToV, ABSENT);
    Arrays.fill(nextInBucketVToK, ABSENT);
    this.floodedTables = tables;
    return tables;
  }

  /** Number of entries chained in the bucket of {@code hash}; ends at MAX_HASH_BUCKET_LENGTH. */
  private int bucketLength(int[] hashTable, int[] nextInBucket, int hash) {
    int length = 0;
    for (int entry = hashTable[bucket(hash)];
        entry != ABSENT && length < MAX_HASH_BUCKET_LENGTH;
        entry = nextInBucket[entry]) {
      length++;
    }
    return length;
  }

  /**
   * Converts to the flooding-resistant tables before an insertion whose key bucket or value bucket
   * already holds MAX_HASH_BUCKET_LENGTH entries (the flags select which side is checked). Called while
   * the bucket tables are consistent, before the entry is unlinked or linked.
   */
  private void convertIfFlooded(int keyHash, boolean checkKey, int valueHash, boolean checkValue) {
    if (floodedTables == null
        && ((checkKey && bucketLength(hashTableKToV, nextInBucketKToV, keyHash) >= MAX_HASH_BUCKET_LENGTH)
            || (checkValue
                && bucketLength(hashTableVToK, nextInBucketVToK, valueHash) >= MAX_HASH_BUCKET_LENGTH))) {
      convertToHashFloodingResistantImplementation();
    }
  }

  /** Returns an int array of the specified size, filled with ABSENT. */
  private static int[] createFilledWithAbsent(int size) {
    int[] array = new int[size];
    Arrays.fill(array, ABSENT);
    return array;
  }

  /** Equivalent to {@code Arrays.copyOf(array, newSize)}, save that the new elements are ABSENT. */
  private static int[] expandAndFillWithAbsent(int[] array, int newSize) {
    int oldSize = array.length;
    int[] result = Arrays.copyOf(array, newSize);
    Arrays.fill(result, oldSize, newSize, ABSENT);
    return result;
  }

  @Override
  public int size() {
    return size;
  }

  /**
   * Ensures that all of the internal structures in the HashBiMap are ready for this many elements.
   */
  private void ensureCapacity(int minCapacity) {
    if (nextInBucketKToV.length < minCapacity) {
      int oldCapacity = nextInBucketKToV.length;
      int newCapacity = ImmutableCollection.Builder.expandedCapacity(oldCapacity, minCapacity);

      keys = Arrays.copyOf(keys, newCapacity);
      values = Arrays.copyOf(values, newCapacity);
      stamps = Arrays.copyOf(stamps, newCapacity);
      nextInBucketKToV = expandAndFillWithAbsent(nextInBucketKToV, newCapacity);
      nextInBucketVToK = expandAndFillWithAbsent(nextInBucketVToK, newCapacity);
      prevInInsertionOrder = expandAndFillWithAbsent(prevInInsertionOrder, newCapacity);
      nextInInsertionOrder = expandAndFillWithAbsent(nextInInsertionOrder, newCapacity);
    }

    if (floodedTables == null && hashTableKToV.length < minCapacity) {
      int newTableSize = Hashing.closedTableSize(minCapacity, 1.0);
      hashTableKToV = createFilledWithAbsent(newTableSize);
      hashTableVToK = createFilledWithAbsent(newTableSize);

      for (int entryToRehash = 0; entryToRehash < size; entryToRehash++) {
        int keyHash = smearedHash(keys[entryToRehash]);
        int keyBucket = bucket(keyHash);
        nextInBucketKToV[entryToRehash] = hashTableKToV[keyBucket];
        hashTableKToV[keyBucket] = entryToRehash;

        int valueHash = smearedHash(values[entryToRehash]);
        int valueBucket = bucket(valueHash);
        nextInBucketVToK[entryToRehash] = hashTableVToK[valueBucket];
        hashTableVToK[valueBucket] = entryToRehash;
      }
    }
  }

  /**
   * Returns the bucket (in either the K-to-V or V-to-K tables) where elements with the specified
   * hash could be found, if present, or could be inserted.
   */
  private int bucket(int hash) {
    return hash & (hashTableKToV.length - 1);
  }

  /** Given a key, returns the index of the entry in the tables, or ABSENT if not found. */
  private int findEntryByKey(@Nullable Object key) {
    return findEntryByKey(key, smearedHash(key));
  }

  /**
   * Given a key and its hash, returns the index of the entry in the tables, or ABSENT if not found.
   */
  private int findEntryByKey(@Nullable Object key, int keyHash) {
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      Integer entry = tables.kToV.get(key);
      return entry == null ? ABSENT : entry;
    }
    return findEntry(key, keyHash, hashTableKToV, nextInBucketKToV, keys);
  }

  /** Given a value, returns the index of the entry in the tables, or ABSENT if not found. */
  private int findEntryByValue(@Nullable Object value) {
    return findEntryByValue(value, smearedHash(value));
  }

  /**
   * Given a value and its hash, returns the index of the entry in the tables, or ABSENT if not
   * found.
   */
  private int findEntryByValue(@Nullable Object value, int valueHash) {
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      Integer entry = tables.vToK.get(value);
      return entry == null ? ABSENT : entry;
    }
    return findEntry(value, valueHash, hashTableVToK, nextInBucketVToK, values);
  }

  private int findEntry(
      @Nullable Object o,
      int oHash,
      int[] hashTable,
      int[] nextInBucket,
      @Nullable Object[] array) {
    for (int entry = hashTable[bucket(oHash)]; entry != ABSENT; entry = nextInBucket[entry]) {
      if (Objects.equals(array[entry], o)) {
        return entry;
      }
    }
    return ABSENT;
  }

  @Override
  public boolean containsKey(@Nullable Object key) {
    return findEntryByKey(key) != ABSENT;
  }

  /**
   * Returns {@code true} if this BiMap contains an entry whose value is equal to {@code value} (or,
   * equivalently, if this inverse view contains a key that is equal to {@code value}).
   *
   * <p>Due to the property that values in a BiMap are unique, this will tend to execute in
   * faster-than-linear time.
   *
   * @param value the object to search for in the values of this BiMap
   * @return true if a mapping exists from a key to the specified value
   */
  @Override
  public boolean containsValue(@Nullable Object value) {
    return findEntryByValue(value) != ABSENT;
  }

  @Override
  public @Nullable V get(@Nullable Object key) {
    int entry = findEntryByKey(key);
    return (entry == ABSENT) ? null : values[entry];
  }

  @Nullable K getInverse(@Nullable Object value) {
    int entry = findEntryByValue(value);
    return (entry == ABSENT) ? null : keys[entry];
  }

  @CanIgnoreReturnValue
  @Override
  public @Nullable V put(@ParametricNullness K key, @ParametricNullness V value) {
    return put(key, value, false);
  }

  private @Nullable V put(@ParametricNullness K key, @ParametricNullness V value, boolean force) {
    int keyHash = smearedHash(key);
    int entryForKey = findEntryByKey(key, keyHash);
    if (entryForKey != ABSENT) {
      V oldValue = values[entryForKey];
      if (Objects.equals(oldValue, value)) {
        return value;
      } else {
        replaceValueInEntry(entryForKey, value, force);
        return oldValue;
      }
    }

    int valueHash = smearedHash(value);
    int valueEntry = findEntryByValue(value, valueHash);
    if (force) {
      if (valueEntry != ABSENT) {
        removeEntryValueHashKnown(valueEntry, valueHash);
      }
    } else {
      checkArgument(valueEntry == ABSENT, "value already present: %s", value);
    }

    ensureCapacity(size + 1);
    convertIfFlooded(keyHash, true, valueHash, true);
    keys[size] = key;
    values[size] = value;
    stamps[size] = nextStamp++;

    insertIntoTableKToV(size, keyHash);
    insertIntoTableVToK(size, valueHash);

    setSucceeds(lastInInsertionOrder, size);
    setSucceeds(size, ENDPOINT);
    size++;
    modCount++;
    return null;
  }

  @CanIgnoreReturnValue
  @Override
  public @Nullable V forcePut(@ParametricNullness K key, @ParametricNullness V value) {
    return put(key, value, true);
  }

  @CanIgnoreReturnValue
  private @Nullable K putInverse(
      @ParametricNullness V value, @ParametricNullness K key, boolean force) {
    int valueHash = smearedHash(value);
    int entryForValue = findEntryByValue(value, valueHash);
    if (entryForValue != ABSENT) {
      K oldKey = keys[entryForValue];
      if (Objects.equals(oldKey, key)) {
        return key;
      } else {
        replaceKeyInEntry(entryForValue, key, force);
        return oldKey;
      }
    }

    int predecessor = lastInInsertionOrder;
    int keyHash = smearedHash(key);
    int keyEntry = findEntryByKey(key, keyHash);
    if (force) {
      if (keyEntry != ABSENT) {
        predecessor = prevInInsertionOrder[keyEntry];
        removeEntryKeyHashKnown(keyEntry, keyHash);
        if (predecessor == size) {
          // Removing keyEntry moved the last physical slot into its place.
          predecessor = keyEntry;
        }
      }
    } else {
      checkArgument(keyEntry == ABSENT, "key already present: %s", key);
    }

    // insertion point for new entry is after predecessor
    // note predecessor must still be a valid entry: either we deleted an entry that was *not*
    // predecessor, or we didn't delete anything

    ensureCapacity(size + 1);
    convertIfFlooded(keyHash, true, valueHash, true);
    keys[size] = key;
    values[size] = value;
    stamps[size] = nextStamp++;

    insertIntoTableKToV(size, keyHash);
    insertIntoTableVToK(size, valueHash);

    int successor =
        (predecessor == ENDPOINT) ? firstInInsertionOrder : nextInInsertionOrder[predecessor];
    setSucceeds(predecessor, size);
    setSucceeds(size, successor);
    size++;
    modCount++;
    return null;
  }

  /**
   * Updates the pointers of the insertion order linked list so that {@code next} follows {@code
   * prev}. {@code ENDPOINT} represents either the first or last entry in the entire map (as
   * appropriate).
   */
  private void setSucceeds(int prev, int next) {
    if (prev == ENDPOINT) {
      firstInInsertionOrder = next;
    } else {
      nextInInsertionOrder[prev] = next;
    }
    if (next == ENDPOINT) {
      lastInInsertionOrder = prev;
    } else {
      prevInInsertionOrder[next] = prev;
    }
  }

  /**
   * Updates the K-to-V hash table to include the entry at the specified index, which is assumed to
   * have not yet been added.
   */
  private void insertIntoTableKToV(int entry, int keyHash) {
    checkArgument(entry != ABSENT);
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      tables.kToV.put(keys[entry], entry);
      return;
    }
    int keyBucket = bucket(keyHash);
    nextInBucketKToV[entry] = hashTableKToV[keyBucket];
    hashTableKToV[keyBucket] = entry;
  }

  /**
   * Updates the V-to-K hash table to include the entry at the specified index, which is assumed to
   * have not yet been added.
   */
  private void insertIntoTableVToK(int entry, int valueHash) {
    checkArgument(entry != ABSENT);
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      tables.vToK.put(values[entry], entry);
      return;
    }
    int valueBucket = bucket(valueHash);
    nextInBucketVToK[entry] = hashTableVToK[valueBucket];
    hashTableVToK[valueBucket] = entry;
  }

  /**
   * Updates the K-to-V hash table to remove the entry at the specified index, which is assumed to
   * be present. Does not update any other data structures.
   */
  private void deleteFromTableKToV(int entry, int keyHash) {
    checkArgument(entry != ABSENT);
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      tables.kToV.remove(keys[entry]);
      return;
    }
    int keyBucket = bucket(keyHash);

    if (hashTableKToV[keyBucket] == entry) {
      hashTableKToV[keyBucket] = nextInBucketKToV[entry];
      nextInBucketKToV[entry] = ABSENT;
      return;
    }

    int prevInBucket = hashTableKToV[keyBucket];
    for (int entryInBucket = nextInBucketKToV[prevInBucket];
        entryInBucket != ABSENT;
        entryInBucket = nextInBucketKToV[entryInBucket]) {
      if (entryInBucket == entry) {
        nextInBucketKToV[prevInBucket] = nextInBucketKToV[entry];
        nextInBucketKToV[entry] = ABSENT;
        return;
      }
      prevInBucket = entryInBucket;
    }
    throw new AssertionError("Expected to find entry with key " + keys[entry]);
  }

  /**
   * Updates the V-to-K hash table to remove the entry at the specified index, which is assumed to
   * be present. Does not update any other data structures.
   */
  private void deleteFromTableVToK(int entry, int valueHash) {
    checkArgument(entry != ABSENT);
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      tables.vToK.remove(values[entry]);
      return;
    }
    int valueBucket = bucket(valueHash);

    if (hashTableVToK[valueBucket] == entry) {
      hashTableVToK[valueBucket] = nextInBucketVToK[entry];
      nextInBucketVToK[entry] = ABSENT;
      return;
    }

    int prevInBucket = hashTableVToK[valueBucket];
    for (int entryInBucket = nextInBucketVToK[prevInBucket];
        entryInBucket != ABSENT;
        entryInBucket = nextInBucketVToK[entryInBucket]) {
      if (entryInBucket == entry) {
        nextInBucketVToK[prevInBucket] = nextInBucketVToK[entry];
        nextInBucketVToK[entry] = ABSENT;
        return;
      }
      prevInBucket = entryInBucket;
    }
    throw new AssertionError("Expected to find entry with value " + values[entry]);
  }

  /**
   * Updates the specified entry to point to the new value: removes the old value from the V-to-K
   * mapping and puts the new one in. The entry does not move in the insertion order of the bimap.
   */
  private void replaceValueInEntry(int entry, @ParametricNullness V newValue, boolean force) {
    checkArgument(entry != ABSENT);
    int newValueHash = smearedHash(newValue);
    int newValueIndex = findEntryByValue(newValue, newValueHash);
    if (newValueIndex != ABSENT) {
      if (force) {
        removeEntryValueHashKnown(newValueIndex, newValueHash);
        if (entry == size) { // this entry got moved to newValueIndex
          entry = newValueIndex;
        }
      } else {
        throw new IllegalArgumentException("value already present: " + newValue);
      }
    }
    convertIfFlooded(0, false, newValueHash, true);
    // Retain the JRE replacement epoch while leaving insertion order unchanged.
    deleteFromTableVToK(entry, smearedHash(values[entry]));
    values[entry] = newValue;
    stamps[entry] = nextStamp++;
    insertIntoTableVToK(entry, newValueHash);
    modCount += REPLACEMENT_MOD_COUNT;
  }

  /**
   * Updates the specified entry to point to the new value: removes the old value from the V-to-K
   * mapping and puts the new one in. The entry is moved to the end of the insertion order, or to
   * the position of the new key if it was previously present.
   */
  private void replaceKeyInEntry(int entry, @ParametricNullness K newKey, boolean force) {
    checkArgument(entry != ABSENT);
    int newKeyHash = smearedHash(newKey);
    int newKeyIndex = findEntryByKey(newKey, newKeyHash);

    int newPredecessor = lastInInsertionOrder;
    int newSuccessor = ENDPOINT;
    if (newKeyIndex != ABSENT) {
      if (force) {
        newPredecessor = prevInInsertionOrder[newKeyIndex];
        newSuccessor = nextInInsertionOrder[newKeyIndex];
        removeEntryKeyHashKnown(newKeyIndex, newKeyHash);
        if (entry == size) { // this entry got moved to newKeyIndex
          entry = newKeyIndex;
        }
      } else {
        throw new IllegalArgumentException("key already present: " + newKey);
      }
    }
    // Normalize moved slots before removing references to the entry being replaced.
    if (newPredecessor == size) {
      newPredecessor = newKeyIndex;
    }
    if (newSuccessor == size) {
      newSuccessor = newKeyIndex;
    }
    if (newPredecessor == entry) {
      newPredecessor = prevInInsertionOrder[entry];
    }
    if (newSuccessor == entry) {
      newSuccessor = nextInInsertionOrder[entry];
    }

    int oldPredecessor = prevInInsertionOrder[entry];
    int oldSuccessor = nextInInsertionOrder[entry];
    setSucceeds(oldPredecessor, oldSuccessor); // remove from insertion order linked list

    convertIfFlooded(newKeyHash, true, 0, false);
    deleteFromTableKToV(entry, smearedHash(keys[entry]));
    keys[entry] = newKey;
    stamps[entry] = nextStamp++;
    insertIntoTableKToV(entry, smearedHash(newKey));

    // insert into insertion order linked list, usually at the end
    setSucceeds(newPredecessor, entry);
    setSucceeds(entry, newSuccessor);
    modCount += REPLACEMENT_MOD_COUNT;
  }

  @CanIgnoreReturnValue
  @Override
  public @Nullable V remove(@Nullable Object key) {
    int keyHash = smearedHash(key);
    int entry = findEntryByKey(key, keyHash);
    if (entry == ABSENT) {
      return null;
    } else {
      V value = values[entry];
      removeEntryKeyHashKnown(entry, keyHash);
      return value;
    }
  }

  private @Nullable K removeInverse(@Nullable Object value) {
    int valueHash = smearedHash(value);
    int entry = findEntryByValue(value, valueHash);
    if (entry == ABSENT) {
      return null;
    } else {
      K key = keys[entry];
      removeEntryValueHashKnown(entry, valueHash);
      return key;
    }
  }

  /** Removes the entry at the specified index with no additional data. */
  private void removeEntry(int entry) {
    removeEntryKeyHashKnown(entry, smearedHash(keys[entry]));
  }

  /** Removes the entry at the specified index, given the hash of its key and value. */
  private void removeEntry(int entry, int keyHash, int valueHash) {
    checkArgument(entry != ABSENT);
    deleteFromTableKToV(entry, keyHash);
    deleteFromTableVToK(entry, valueHash);

    int oldPredecessor = prevInInsertionOrder[entry];
    int oldSuccessor = nextInInsertionOrder[entry];
    setSucceeds(oldPredecessor, oldSuccessor);

    moveEntryToIndex(size - 1, entry);
    keys[size - 1] = null;
    values[size - 1] = null;
    size--;
    modCount++;
  }

  /** Removes the entry at the specified index, given the hash of its key. */
  private void removeEntryKeyHashKnown(int entry, int keyHash) {
    removeEntry(entry, keyHash, smearedHash(values[entry]));
  }

  /** Removes the entry at the specified index, given the hash of its value. */
  private void removeEntryValueHashKnown(int entry, int valueHash) {
    removeEntry(entry, smearedHash(keys[entry]), valueHash);
  }

  /**
   * Moves the entry previously positioned at {@code src} to {@code dest}. Assumes the entry
   * previously at {@code src} has already been removed from the data structures.
   */
  private void moveEntryToIndex(int src, int dest) {
    if (src == dest) {
      return;
    }
    int predecessor = prevInInsertionOrder[src];
    int successor = nextInInsertionOrder[src];
    setSucceeds(predecessor, dest);
    setSucceeds(dest, successor);

    K key = keys[src];
    V value = values[src];

    keys[dest] = key;
    values[dest] = value;
    stamps[dest] = stamps[src];

    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      tables.kToV.put(key, dest);
      tables.vToK.put(value, dest);
      return;
    }

    // update pointers in hashTableKToV
    int keyHash = smearedHash(key);
    int keyBucket = bucket(keyHash);
    if (hashTableKToV[keyBucket] == src) {
      hashTableKToV[keyBucket] = dest;
    } else {
      int prevInBucket = hashTableKToV[keyBucket];
      for (int entryInBucket = nextInBucketKToV[prevInBucket];
          /* should never reach end */ ;
          entryInBucket = nextInBucketKToV[entryInBucket]) {
        if (entryInBucket == src) {
          nextInBucketKToV[prevInBucket] = dest;
          break;
        }
        prevInBucket = entryInBucket;
      }
    }
    nextInBucketKToV[dest] = nextInBucketKToV[src];
    nextInBucketKToV[src] = ABSENT;

    // update pointers in hashTableVToK
    int valueHash = smearedHash(value);
    int valueBucket = bucket(valueHash);
    if (hashTableVToK[valueBucket] == src) {
      hashTableVToK[valueBucket] = dest;
    } else {
      int prevInBucket = hashTableVToK[valueBucket];
      for (int entryInBucket = nextInBucketVToK[prevInBucket];
          /* should never reach end*/ ;
          entryInBucket = nextInBucketVToK[entryInBucket]) {
        if (entryInBucket == src) {
          nextInBucketVToK[prevInBucket] = dest;
          break;
        }
        prevInBucket = entryInBucket;
      }
    }
    nextInBucketVToK[dest] = nextInBucketVToK[src];
    nextInBucketVToK[src] = ABSENT;
  }

  @Override
  public void clear() {
    // Both bucket lanes are already ABSENT after the final ordinary removal.
    // Preserve the iterator epoch while skipping scans of large empty tables.
    if (size == 0 && floodedTables == null && hashTableKToV.length >= 1024) {
      modCount++;
      return;
    }
    Arrays.fill(keys, 0, size, null);
    Arrays.fill(values, 0, size, null);
    FloodedTables<K, V> tables = floodedTables;
    if (tables != null) {
      tables.kToV.clear();
      tables.vToK.clear();
    }
    Arrays.fill(hashTableKToV, ABSENT);
    Arrays.fill(hashTableVToK, ABSENT);
    Arrays.fill(nextInBucketKToV, 0, size, ABSENT);
    Arrays.fill(nextInBucketVToK, 0, size, ABSENT);
    Arrays.fill(prevInInsertionOrder, 0, size, ABSENT);
    Arrays.fill(nextInInsertionOrder, 0, size, ABSENT);
    size = 0;
    firstInInsertionOrder = ENDPOINT;
    lastInInsertionOrder = ENDPOINT;
    modCount++;
  }

  /** Lets an API entry update only its originating iterator after an authorized replacement. */
  private interface EntryMutationListener {
    void entryReplaced();
  }

  /** Shared supertype of keySet, values, entrySet, and inverse.entrySet. */
  private abstract static class View<
          K extends @Nullable Object, V extends @Nullable Object, T extends @Nullable Object>
      extends AbstractSet<T> {
    final HashBiMap<K, V> biMap;

    View(HashBiMap<K, V> biMap) {
      this.biMap = biMap;
    }

    @ParametricNullness
    abstract T forEntry(int entry, EntryMutationListener listener);

    @Override
    public final Iterator<T> iterator() {
      return new ViewIterator();
    }

    private final class ViewIterator implements Iterator<T>, EntryMutationListener {
      private int index = biMap.firstInInsertionOrder;
      private int indexToRemove = ABSENT;
      private int expectedModCount = biMap.modCount;

      // Calls to setValue on inverse entries can move already-visited entries to the end.
      // Make sure we don't visit those.
      private int remaining = biMap.size;

      private void checkForComodification() {
        if (biMap.modCount != expectedModCount) {
          throw new ConcurrentModificationException();
        }
      }

      @Override
      public boolean hasNext() {
        checkForComodification();
        return index != ENDPOINT && remaining > 0;
      }

      @Override
      @ParametricNullness
      public T next() {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        T result = forEntry(index, this);
        indexToRemove = index;
        index = biMap.nextInInsertionOrder[index];
        remaining--;
        return result;
      }

      @Override
      public void remove() {
        checkForComodification();
        checkRemove(indexToRemove != ABSENT);
        biMap.removeEntry(indexToRemove);
        if (index == biMap.size) {
          index = indexToRemove;
        }
        indexToRemove = ABSENT;
        expectedModCount = biMap.modCount;
      }

      @Override
      public void entryReplaced() {
        // Account only for this entry's write. An unrelated change may have reused
        // the slot remembered by remove(), even when this entry is still valid.
        expectedModCount += REPLACEMENT_MOD_COUNT;
      }
    }

    @Override
    public final int size() {
      return biMap.size;
    }

    @Override
    public final void clear() {
      biMap.clear();
    }
  }

  @Override
  public Set<K> keySet() {
    return new KeySet();
  }

  private final class KeySet extends View<K, V, K> {
    KeySet() {
      super(HashBiMap.this);
    }

    @Override
    @ParametricNullness
    K forEntry(int entry, EntryMutationListener listener) {
      // The cast is safe because we call forEntry only for indexes that contain entries.
      return uncheckedCastNullableTToT(keys[entry]);
    }

    @Override
    public boolean contains(@Nullable Object o) {
      return HashBiMap.this.containsKey(o);
    }

    @Override
    public boolean remove(@Nullable Object o) {
      int oHash = smearedHash(o);
      int entry = findEntryByKey(o, oHash);
      if (entry != ABSENT) {
        removeEntryKeyHashKnown(entry, oHash);
        return true;
      } else {
        return false;
      }
    }
  }

  @Override
  public Set<V> values() {
    return new ValueSet();
  }

  private final class ValueSet extends View<K, V, V> {
    ValueSet() {
      super(HashBiMap.this);
    }

    @Override
    @ParametricNullness
    V forEntry(int entry, EntryMutationListener listener) {
      // The cast is safe because we call forEntry only for indexes that contain entries.
      return uncheckedCastNullableTToT(values[entry]);
    }

    @Override
    public boolean contains(@Nullable Object o) {
      return HashBiMap.this.containsValue(o);
    }

    @Override
    public boolean remove(@Nullable Object o) {
      int oHash = smearedHash(o);
      int entry = findEntryByValue(o, oHash);
      if (entry != ABSENT) {
        removeEntryValueHashKnown(entry, oHash);
        return true;
      } else {
        return false;
      }
    }
  }

  @Override
  Iterator<Entry<K, V>> entryIterator() {
    return new EntrySet().iterator();
  }

  private final class EntrySet extends View<K, V, Entry<K, V>> {
    EntrySet() {
      super(HashBiMap.this);
    }

    @Override
    public boolean contains(@Nullable Object o) {
      if (o instanceof Entry) {
        Entry<?, ?> e = (Entry<?, ?>) o;
        Object k = e.getKey();
        Object v = e.getValue();
        int eIndex = findEntryByKey(k);
        return eIndex != ABSENT && Objects.equals(v, values[eIndex]);
      }
      return false;
    }

    @CanIgnoreReturnValue
    @Override
    public boolean remove(@Nullable Object o) {
      if (o instanceof Entry) {
        Entry<?, ?> e = (Entry<?, ?>) o;
        Object k = e.getKey();
        Object v = e.getValue();
        int kHash = smearedHash(k);
        int eIndex = findEntryByKey(k, kHash);
        if (eIndex != ABSENT && Objects.equals(v, values[eIndex])) {
          removeEntryKeyHashKnown(eIndex, kHash);
          return true;
        }
      }
      return false;
    }

    @Override
    Entry<K, V> forEntry(int entry, EntryMutationListener listener) {
      return new EntryForKey(entry, listener);
    }
  }

  /**
   * An {@code Entry} implementation that follows its mapping around the map -- that is, if the slot
   * of the key is moved, it will account for that -- while not doing any extra work if the key has
   * not moved. It holds the key, the value and the stamp of the mapping it was created for, like
   * the node that the upstream entry holds: {@link #getValue()} returns that value, and {@link
   * #setValue} throws {@code IllegalStateException} once that mapping was removed or replaced
   * through another API, even if the key was inserted again.
   */
  private final class EntryForKey extends AbstractMapEntry<K, V> {
    @ParametricNullness final K key;
    @ParametricNullness V value;
    int stamp;
    int index;

    private final EntryMutationListener listener;

    EntryForKey(int index, EntryMutationListener listener) {
      this.listener = listener;
      // The casts are safe because we call forEntry only for indexes that contain entries.
      this.key = uncheckedCastNullableTToT(keys[index]);
      this.value = uncheckedCastNullableTToT(values[index]);
      this.stamp = stamps[index];
      this.index = index;
    }

    void updateIndex() {
      if (index == ABSENT || index >= size || !Objects.equals(keys[index], key)) {
        index = findEntryByKey(key);
      }
    }

    @Override
    @ParametricNullness
    public K getKey() {
      return key;
    }

    @Override
    @ParametricNullness
    public V getValue() {
      return value;
    }

    @Override
    @ParametricNullness
    public V setValue(@ParametricNullness V value) {
      updateIndex();
      checkState(index != ABSENT && stamps[index] == stamp, "entry no longer in map");
      V oldValue = this.value;
      if (Objects.equals(oldValue, value)) {
        return value;
      }
      // Without force the entry keeps its slot, so `index` stays valid.
      replaceValueInEntry(index, value, false);
      this.value = value;
      this.stamp = stamps[index];
      listener.entryReplaced();
      return oldValue;
    }
  }

  @Override
  public void forEach(BiConsumer<? super K, ? super V> action) {
    checkNotNull(action);
    for (int entry = firstInInsertionOrder;
        entry != ENDPOINT;
        entry = nextInInsertionOrder[entry]) {
      action.accept(keys[entry], values[entry]);
    }
  }

  @SuppressWarnings("CatchingUnchecked") // sneaky checked exception
  @Override
  public void replaceAll(BiFunction<? super K, ? super V, ? extends V> function) {
    checkNotNull(function);
    K[] oldKeys = Arrays.copyOf(keys, size);
    V[] oldValues = Arrays.copyOf(values, size);
    int[] oldStamps = Arrays.copyOf(stamps, size);
    int[] oldNext = Arrays.copyOf(nextInInsertionOrder, size);
    int oldFirst = firstInInsertionOrder;
    clear();
    try {
      for (int entry = oldFirst; entry != ENDPOINT; entry = oldNext[entry]) {
        put(oldKeys[entry], function.apply(oldKeys[entry], oldValues[entry]));
      }
    } catch (Exception e) { // sneaky checked exception
      restoreFromSavedLanes(oldKeys, oldValues, oldStamps, oldNext, oldFirst);
      throw e;
    }
  }

  /**
   * Puts back the mappings saved by {@code replaceAll}, in their old insertion order and with their
   * old stamps, so that entries obtained before the failed call are still in the map.
   */
  private void restoreFromSavedLanes(
      @Nullable K[] oldKeys, @Nullable V[] oldValues, int[] oldStamps, int[] oldNext, int oldFirst) {
    clear();
    for (int entry = oldFirst; entry != ENDPOINT; entry = oldNext[entry]) {
      // The casts are safe because the saved lanes hold the mappings of the map before the call.
      put(uncheckedCastNullableTToT(oldKeys[entry]), uncheckedCastNullableTToT(oldValues[entry]));
      stamps[size - 1] = oldStamps[entry];
    }
  }

  @LazyInit @RetainedWith private transient @Nullable BiMap<V, K> inverse;

  @Override
  public BiMap<V, K> inverse() {
    BiMap<V, K> result = inverse;
    if (result == null) {
      result = inverse = new Inverse<>(this);
    }
    return result;
  }

  private static final class Inverse<K extends @Nullable Object, V extends @Nullable Object>
      extends IteratorBasedAbstractMap<V, K> implements BiMap<V, K>, Serializable {
    final HashBiMap<K, V> obverse;

    Inverse(HashBiMap<K, V> obverse) {
      this.obverse = obverse;
    }

    @Override
    public int size() {
      return obverse.size;
    }

    @Override
    public boolean containsKey(@Nullable Object key) {
      Object obverseValue = key;
      return obverse.containsValue(obverseValue);
    }

    @Override
    public boolean containsValue(@Nullable Object value) {
      Object obverseKey = value;
      return obverse.containsKey(obverseKey);
    }

    @Override
    public @Nullable K get(@Nullable Object key) {
      Object obverseValue = key;
      return obverse.getInverse(obverseValue);
    }

    @CanIgnoreReturnValue
    @Override
    public @Nullable K put(@ParametricNullness V key, @ParametricNullness K value) {
      K obverseKey = value;
      V obverseValue = key;
      return obverse.putInverse(obverseValue, obverseKey, false);
    }

    @CanIgnoreReturnValue
    @Override
    public @Nullable K forcePut(@ParametricNullness V key, @ParametricNullness K value) {
      K obverseKey = value;
      V obverseValue = key;
      return obverse.putInverse(obverseValue, obverseKey, true);
    }

    @CanIgnoreReturnValue
    @Override
    public @Nullable K remove(@Nullable Object key) {
      Object obverseValue = key;
      return obverse.removeInverse(obverseValue);
    }

    @Override
    public BiMap<K, V> inverse() {
      return obverse;
    }

    @Override
    public void clear() {
      obverse.clear();
    }

    @Override
    public Set<V> keySet() {
      return obverse.values();
    }

    @Override
    public Set<K> values() {
      return obverse.keySet();
    }

    @Override
    Iterator<Entry<V, K>> entryIterator() {
      return new InverseEntrySet<>(obverse).iterator();
    }

    @Override
    public void forEach(BiConsumer<? super V, ? super K> action) {
      checkNotNull(action);
      obverse.forEach((k, v) -> action.accept(v, k));
    }

    @SuppressWarnings("CatchingUnchecked") // sneaky checked exception
    @Override
    public void replaceAll(BiFunction<? super V, ? super K, ? extends K> function) {
      checkNotNull(function);
      K[] oldKeys = Arrays.copyOf(obverse.keys, obverse.size);
      V[] oldValues = Arrays.copyOf(obverse.values, obverse.size);
      int[] oldStamps = Arrays.copyOf(obverse.stamps, obverse.size);
      int[] oldNext = Arrays.copyOf(obverse.nextInInsertionOrder, obverse.size);
      int oldFirst = obverse.firstInInsertionOrder;
      clear();
      try {
        for (int entry = oldFirst; entry != ENDPOINT; entry = oldNext[entry]) {
          put(oldValues[entry], function.apply(oldValues[entry], oldKeys[entry]));
        }
      } catch (Exception e) { // sneaky checked exception
        obverse.restoreFromSavedLanes(oldKeys, oldValues, oldStamps, oldNext, oldFirst);
        throw e;
      }
    }

    Object writeReplace() {
      return new InverseSerializedForm<>(obverse);
    }

    @GwtIncompatible
    @J2ktIncompatible
    private void readObject(ObjectInputStream in) throws InvalidObjectException {
      throw new InvalidObjectException("Use InverseSerializedForm");
    }
  }

  private static final class InverseEntrySet<K extends @Nullable Object, V extends @Nullable Object>
      extends View<K, V, Entry<V, K>> {
    InverseEntrySet(HashBiMap<K, V> biMap) {
      super(biMap);
    }

    @Override
    public boolean contains(@Nullable Object o) {
      if (o instanceof Entry) {
        HashBiMap<K, V> obverse = biMap;
        Entry<?, ?> e = (Entry<?, ?>) o;
        Object obverseValue = e.getKey();
        Object obverseKey = e.getValue();
        int eIndex = obverse.findEntryByValue(obverseValue);
        return eIndex != ABSENT && Objects.equals(obverse.keys[eIndex], obverseKey);
      }
      return false;
    }

    @Override
    public boolean remove(@Nullable Object o) {
      if (o instanceof Entry) {
        HashBiMap<K, V> obverse = biMap;
        Entry<?, ?> e = (Entry<?, ?>) o;
        Object obverseValue = e.getKey();
        Object obverseKey = e.getValue();
        int obverseValueHash = smearedHash(obverseValue);
        int eIndex = obverse.findEntryByValue(obverseValue, obverseValueHash);
        if (eIndex != ABSENT && Objects.equals(obverse.keys[eIndex], obverseKey)) {
          obverse.removeEntryValueHashKnown(eIndex, obverseValueHash);
          return true;
        }
      }
      return false;
    }

    @Override
    Entry<V, K> forEntry(int entry, EntryMutationListener listener) {
      return new EntryForValue<>(biMap, entry, listener);
    }
  }

  /**
   * An {@code Entry} implementation for {@link InverseEntrySet} that follows its mapping around the
   * map -- that is, if the slot of the value is moved, it will account for that -- while not doing
   * any extra work if the value has not moved. Like {@link EntryForKey}, it holds the key and the
   * stamp of the mapping it was created for and rejects {@link #setValue} once that mapping was
   * removed or replaced through another API.
   */
  static final class EntryForValue<K extends @Nullable Object, V extends @Nullable Object>
      extends AbstractMapEntry<V, K> {
    final HashBiMap<K, V> obverse;
    @ParametricNullness final V obverseValue;
    @ParametricNullness K obverseKey;
    int stamp;
    int index;

    private final EntryMutationListener listener;

    EntryForValue(HashBiMap<K, V> obverse, int index, EntryMutationListener listener) {
      this.listener = listener;
      this.obverse = obverse;
      // The casts are safe because we call forEntry only for indexes that contain entries.
      this.obverseValue = uncheckedCastNullableTToT(obverse.values[index]);
      this.obverseKey = uncheckedCastNullableTToT(obverse.keys[index]);
      this.stamp = obverse.stamps[index];
      this.index = index;
    }

    private void updateIndex() {
      if (index == ABSENT
          || index >= obverse.size
          || !Objects.equals(obverseValue, obverse.values[index])) {
        index = obverse.findEntryByValue(obverseValue);
      }
    }

    @Override
    @ParametricNullness
    public V getKey() {
      return obverseValue;
    }

    @Override
    @ParametricNullness
    public K getValue() {
      // Like EntryForKey.getValue(): the key of the mapping this entry was created for.
      return obverseKey;
    }

    @Override
    @ParametricNullness
    public K setValue(@ParametricNullness K value) {
      K newObverseKey = value;
      updateIndex();
      checkState(index != ABSENT && obverse.stamps[index] == stamp, "entry no longer in map");
      K oldObverseKey = obverseKey;
      if (Objects.equals(oldObverseKey, newObverseKey)) {
        return newObverseKey;
      }
      checkArgument(
          obverse.findEntryByKey(newObverseKey) == ABSENT,
          "value already present: %s",
          newObverseKey);
      // Without force the entry keeps its slot, so `index` stays valid.
      obverse.replaceKeyInEntry(index, newObverseKey, false);
      obverseKey = newObverseKey;
      stamp = obverse.stamps[index];
      listener.entryReplaced();
      return oldObverseKey;
    }
  }

  private static final class InverseSerializedForm<
          K extends @Nullable Object, V extends @Nullable Object>
      implements Serializable {
    private final HashBiMap<K, V> bimap;

    InverseSerializedForm(HashBiMap<K, V> bimap) {
      this.bimap = bimap;
    }

    Object readResolve() {
      return bimap.inverse();
    }

    @GwtIncompatible @J2ktIncompatible
    private static final long serialVersionUID = 2881074110665323944L;
  }

  /**
   * @serialData the number of entries, first key, first value, second key, second value, and so on.
   */
  @GwtIncompatible
  @J2ktIncompatible
  private void writeObject(ObjectOutputStream stream) throws IOException {
    stream.defaultWriteObject();
    Serialization.writeMap(this, stream);
  }

  @GwtIncompatible
  @J2ktIncompatible
  private void readObject(ObjectInputStream stream) throws IOException, ClassNotFoundException {
    stream.defaultReadObject();
    int size = stream.readInt();
    init(16); // resist hostile attempts to allocate gratuitous heap
    Serialization.populateMap(this, stream, size);
  }

  @GwtIncompatible @J2ktIncompatible private static final long serialVersionUID = 0;
}
