package com.memgres.engine;

import com.memgres.engine.util.Cols;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * A hash-map based index for a set of columns on a table.
 * Used to accelerate PK/UNIQUE constraint checks and FK lookups.
 *
 * Keys are normalized so that type-equivalent values (e.g. Integer 1 and Long 1)
 * produce the same hash code and compare as equal.
 */
public class TableIndex {

    private final String constraintName;
    private final int[] columnIndices;
    private final boolean unique;
    private final DataType[] keyTypes;

    // key → one row (stored bare) or, once a key holds more than one row, a List of rows.
    // A unique index has to be able to hold two rows under one key: a DEFERRABLE constraint
    // whose check has not run yet, and the mid-statement moment of a multi-row UPDATE, both
    // put a genuine duplicate in the table. Overwriting the entry instead lost the original
    // row's key, and removing the newcomer then removed the key altogether — after which the
    // constraint was silently unenforced for every session.
    // ConcurrentHashMap for defensive thread-safety — all mutations are serialized by
    // Table.writeLock, but CHM prevents catastrophic corruption if any path is ever missed.
    private final ConcurrentHashMap<IndexKey, Object> entries = new ConcurrentHashMap<>();

    // Ordered mirror of entries, built lazily on the first range probe and kept in step
    // afterwards. A hash map answers only an exact key, so BETWEEN and the comparison
    // operators fell back to reading the whole relation; this ordered copy lets a range
    // read only the span between its bounds. Rows are never copied — both maps reference
    // the same row arrays — so the mirror costs one tree node per distinct key and nothing
    // per column. Built on first use so a table that never sees a range predicate never
    // pays for it: until then puts touch only the hash map.
    private final Object buildLock = new Object();
    private volatile ConcurrentSkipListMap<IndexKey, Object> ordered;
    private volatile boolean orderedReady;

    public TableIndex(String constraintName, int[] columnIndices, boolean unique,
                      List<Column> tableColumns) {
        this.constraintName = constraintName;
        this.columnIndices = columnIndices;
        this.unique = unique;
        this.keyTypes = keyTypes(tableColumns, columnIndices);
    }

    /**
     * The types of the columns an index keys by, in key order.
     *
     * <p>Almost every type says everything about a value in the value itself, but jsonb does not:
     * it is held as the text it prints as, where the key is the document that text spells. So an
     * index over a jsonb column has to be told which column that is.
     */
    static DataType[] keyTypes(List<Column> tableColumns, int[] columnIndices) {
        DataType[] types = new DataType[columnIndices.length];
        for (int i = 0; i < columnIndices.length; i++) {
            int at = columnIndices[i];
            types[i] = at >= 0 && at < tableColumns.size() ? tableColumns.get(at).getType() : null;
        }
        return types;
    }

    public String getConstraintName() { return constraintName; }
    public int[] getColumnIndices() { return columnIndices; }
    public boolean isUnique() { return unique; }

    /** Extract and normalize the key values from a row. */
    public IndexKey extractKey(Object[] row) {
        Object[] vals = new Object[columnIndices.length];
        for (int i = 0; i < columnIndices.length; i++) {
            vals[i] = normalize(row[columnIndices[i]], keyTypes[i]);
        }
        return new IndexKey(vals);
    }

    /** Add a row to the index. */
    public void put(Object[] row) {
        IndexKey key = extractKey(row);
        if (unique) {
            // Skip NULL keys in unique indexes. NULLs are distinct, so they never
            // participate in conflict checks, and storing them would cause collisions
            // when multiple rows have NULL in the indexed column.
            for (Object v : key.values) {
                if (v == null) return;
            }
        }
        Object existing = entries.get(key);
        Object value;
        if (existing == null) {
            value = row;
        } else if (existing instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object[]> list = (List<Object[]>) existing;
            for (Object[] present : list) {
                if (present == row) return;
            }
            list.add(row);
            value = list;
        } else if (existing == row) {
            return;
        } else {
            List<Object[]> list = new ArrayList<>(2);
            list.add((Object[]) existing);
            list.add(row);
            value = list;
        }
        entries.put(key, value);
        // Always settle the mirror's readiness before writing it: a build running on a
        // reader's thread may have copied entries without this key (its iterator is only
        // weakly consistent), so this write is what guarantees the key reaches the mirror.
        // Skipping it when not yet ready could leave the row in the hash map and absent
        // from the ordered copy for good.
        ensureOrdered();
        ordered.put(key, value);
    }

    /**
     * Move an updated row's entry from the key its old values gave it to the key its new ones do.
     *
     * <p>Readers probe an index without holding the table's write lock, so the row has to be
     * reachable under some key at every instant of the update. A key the update does not change is
     * therefore left standing rather than removed and written back, and a key it does change is
     * written under the new value before the old one is given up. A reader that finds the row under
     * both keys for a moment still has the query's own WHERE clause to decide whether it answers;
     * a reader that finds it under neither has nothing left to look at and reports a committed row
     * missing.
     *
     * <p>Call with {@code row} already holding its new values.
     */
    public void moveEntry(Object[] row, Object[] oldValues) {
        IndexKey oldKey = keyOfValues(oldValues);
        put(row);
        if (!oldKey.equals(extractKey(row))) {
            removeByKey(oldKey, row);
        }
    }

    /** Remove a row from the index using the current column values in the row. */
    public void remove(Object[] row) {
        removeByKey(extractKey(row), row);
    }

    /** Remove a row from the index using explicitly provided old key values. */
    public void removeByOldValues(Object[] oldValues, Object[] row) {
        removeByKey(keyOfValues(oldValues), row);
    }

    /** The key a full-width array of column values falls under. */
    private IndexKey keyOfValues(Object[] values) {
        Object[] vals = new Object[columnIndices.length];
        for (int i = 0; i < columnIndices.length; i++) {
            vals[i] = normalize(values[columnIndices[i]], keyTypes[i]);
        }
        return new IndexKey(vals);
    }

    private void removeByKey(IndexKey key, Object[] row) {
        Object existing = entries.get(key);
        if (existing == null) return;
        if (existing instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object[]> list = (List<Object[]>) existing;
            list.removeIf(r -> r == row);
            if (list.isEmpty()) {
                entries.remove(key);
            } else if (list.size() == 1) {
                // Collapse back to the bare form so the ordinary one-row-per-key case
                // never pays for a list.
                entries.put(key, list.get(0));
            }
            if (orderedReady) {
                // The skip list shares the list object, so the in-place removals above
                // are already visible through it; only a collapsed value or a removed
                // key needs rewriting here.
                Object current = entries.get(key);
                if (current == null) {
                    ordered.remove(key);
                } else {
                    ordered.put(key, current);
                }
            }
        } else if (existing == row) {
            entries.remove(key);
            if (orderedReady) {
                ordered.remove(key);
            }
        }
    }

    /**
     * For unique indexes: check if a key already exists (excluding a specific row).
     * Returns the conflicting row, or null if no conflict.
     */
    public Object[] findConflict(Object[] row, Object[] excludeRow) {
        IndexKey key = extractKey(row);
        // If any key column is null, no conflict (NULLs are distinct by default)
        for (Object v : key.values) {
            if (v == null) return null;
        }
        Object existing = entries.get(key);
        if (existing == null) return null;
        if (existing instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object[]> list = (List<Object[]>) existing;
            for (Object[] found : list) {
                if (found != excludeRow) return found;
            }
            return null;
        }
        Object[] found = (Object[]) existing;
        return (found != excludeRow) ? found : null;
    }

    /**
     * Look up a row by key values (for FK validation).
     * Returns true if at least one matching row exists.
     */
    public boolean containsKey(Object[] keyValues) {
        IndexKey key = makeKey(keyValues);
        return entries.containsKey(key);
    }

    /**
     * Find all rows matching the given key values (for FK CASCADE).
     * Returns empty list if none found.
     */
    public List<Object[]> findAll(Object[] keyValues) {
        IndexKey key = makeKey(keyValues);
        Object existing = entries.get(key);
        if (existing == null) return Cols.listOf();
        if (existing instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object[]> list = (List<Object[]>) existing;
            return new ArrayList<>(list);
        }
        return Collections.singletonList((Object[]) existing);
    }

    /** Clear all entries. */
    public void clear() {
        entries.clear();
        if (orderedReady) {
            ordered.clear();
        }
    }

    /** Number of distinct keys in the index. */
    public int size() {
        return entries.size();
    }

    /**
     * Build the ordered mirror on first use. The flip to ready happens inside the build
     * lock, so a writer that arrives mid-build waits for the build and then writes its own
     * key into the mirror itself: every mutation completed before the copy is captured by
     * it, and every one made during or after it writes the mirror on its own. No key can
     * fall between the two.
     */
    private void ensureOrdered() {
        if (orderedReady) return;
        synchronized (buildLock) {
            if (orderedReady) return;
            ConcurrentSkipListMap<IndexKey, Object> fresh =
                    new ConcurrentSkipListMap<>(IndexKey::compareTo);
            fresh.putAll(entries);
            ordered = fresh;
            orderedReady = true;
        }
    }

    /**
     * Rows whose key lies between the given bounds, or every row when both bounds are null.
     *
     * <p>The bounds are arrays of the same width as the index key, already in the form the
     * column stores. A key with any null component is left out whatever the bounds say:
     * SQL gives a comparison against NULL the unknown verdict, so no range predicate can
     * match such a row, and a non-unique index files NULL keys where only the unique ones
     * leave them out.
     *
     * @param lower lower bound values, or null for unbounded below
     * @param lowerInclusive whether a row exactly at the lower bound belongs
     * @param upper upper bound values, or null for unbounded above
     * @param upperInclusive whether a row exactly at the upper bound belongs
     * @return the rows in the span, in key order
     */
    public List<Object[]> rangeScan(Object[] lower, boolean lowerInclusive,
                                    Object[] upper, boolean upperInclusive) {
        ensureOrdered();
        ConcurrentSkipListMap<IndexKey, Object> map = ordered;
        IndexKey lo = lower == null ? null : makeKey(lower);
        IndexKey hi = upper == null ? null : makeKey(upper);
        // A range whose bounds cross matches nothing: BETWEEN 500 AND 100 is an empty
        // span, not an error, and the skip list refuses to build one. Bounds that meet
        // exactly answer at most the single shared key, and nothing at all when either
        // end of the meeting is exclusive.
        if (lo != null && hi != null) {
            int cmp = lo.compareTo(hi);
            if (cmp > 0 || (cmp == 0 && (!lowerInclusive || !upperInclusive))) {
                return new ArrayList<>();
            }
        }
        SortedMap<IndexKey, Object> span;
        if (lo == null && hi == null) {
            span = map;
        } else if (lo == null) {
            span = map.headMap(hi, upperInclusive);
        } else if (hi == null) {
            span = map.tailMap(lo, lowerInclusive);
        } else {
            span = map.subMap(lo, lowerInclusive, hi, upperInclusive);
        }
        List<Object[]> out = new ArrayList<>();
        for (Map.Entry<IndexKey, Object> e : span.entrySet()) {
            if (e.getKey().hasNullComponent()) continue;
            Object v = e.getValue();
            if (v instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object[]> list = (List<Object[]>) v;
                out.addAll(list);
            } else {
                out.add((Object[]) v);
            }
        }
        return out;
    }

    /**
     * The row filing the lowest key in this index, skipping keys that carry a null
     * component, or {@code null} when no key qualifies. SQL aggregates ignore nulls
     * (MIN over an all-null column is null), so keys with a null component -- which
     * sort lowest -- are stepped over rather than answered. The row is read straight
     * out of the index's stored entry, which holds the original row array, so the
     * value a caller reads from it is the one the column stores, not the key's
     * normalized form: a numeric keeps its declared scale instead of the comparison
     * form {@link #normalize} reduces it to.
     *
     * <p>Visibility is the caller's business: the mirror holds every row in storage,
     * which includes other sessions' uncommitted inserts, so a caller that owes a
     * reader an older view must fall back rather than read here. The caller also
     * needs an index faithful to the reader's view of storage, which it checks
     * before asking -- the mirror is kept in lockstep with {@code put} and the
     * removal paths, so when no other session holds uncommitted work on the
     * relation it shows exactly what a READ COMMITTED reader sees.
     *
     * @return the row with the lowest non-null key, or {@code null}
     */
    public Object[] firstRow() {
        ensureOrdered();
        for (Map.Entry<IndexKey, Object> e : ordered.entrySet()) {
            if (e.getKey().hasNullComponent()) continue;
            return soleRow(e.getValue());
        }
        return null;
    }

    /**
     * The row filing the highest key in this index, skipping null-component keys,
     * or {@code null} when no key qualifies. Same contract as {@link #firstRow()}
     * read from the top of the order instead of the bottom.
     *
     * @return the row with the highest non-null key, or {@code null}
     */
    public Object[] lastRow() {
        ensureOrdered();
        for (Map.Entry<IndexKey, Object> e : ordered.descendingMap().entrySet()) {
            if (e.getKey().hasNullComponent()) continue;
            return soleRow(e.getValue());
        }
        return null;
    }

    /** A mirror entry holds one row, or a list of rows under one shared key. */
    private Object[] soleRow(Object value) {
        if (value instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object[]> list = (List<Object[]>) value;
            return list.isEmpty() ? null : list.get(0);
        }
        return (Object[]) value;
    }

    /**
     * The row filing the lowest key inside the given span, skipping null-component keys,
     * or {@code null} when no key in the span qualifies. The span is expressed exactly as
     * {@link #rangeScan} expresses it -- bound arrays of the key's width, already in the
     * form the column stores; a null side means unbounded in that direction. Unlike
     * {@code rangeScan} this never materializes the span: it steps the skip list to the
     * span's floor (or its ceiling, for the last row) and reads one entry.
     *
     * <p>Same visibility contract as {@link #firstRow()}: the mirror holds storage, the
     * caller owns what its session may see.
     *
     * @param first true for the lowest key in the span, false for the highest
     * @return the row at that extreme, or {@code null}
     */
    public Object[] extremeRowInSpan(boolean first, Object[] lower, boolean lowerInclusive,
                                     Object[] upper, boolean upperInclusive) {
        ensureOrdered();
        ConcurrentSkipListMap<IndexKey, Object> map = ordered;
        IndexKey lo = lower == null ? null : makeKey(lower);
        IndexKey hi = upper == null ? null : makeKey(upper);
        // A span whose bounds cross matches nothing, and so does one whose ends meet
        // exclusively; the skip list would refuse to build it anyway.
        if (lo != null && hi != null) {
            int cmp = lo.compareTo(hi);
            if (cmp > 0 || (cmp == 0 && (!lowerInclusive || !upperInclusive))) return null;
        }
        SortedMap<IndexKey, Object> span;
        if (lo == null && hi == null) {
            span = first ? map : map.descendingMap();
        } else if (lo == null) {
            span = first ? map.headMap(hi, upperInclusive)
                         : map.headMap(hi, upperInclusive).descendingMap();
        } else if (hi == null) {
            span = first ? map.tailMap(lo, lowerInclusive)
                         : map.tailMap(lo, lowerInclusive).descendingMap();
        } else {
            span = first ? map.subMap(lo, lowerInclusive, hi, upperInclusive)
                         : map.subMap(lo, lowerInclusive, hi, upperInclusive).descendingMap();
        }
        for (Map.Entry<IndexKey, Object> e : span.entrySet()) {
            if (e.getKey().hasNullComponent()) continue;
            return soleRow(e.getValue());
        }
        return null;
    }

    private IndexKey makeKey(Object[] keyValues) {
        Object[] vals = new Object[keyValues.length];
        for (int i = 0; i < keyValues.length; i++) {
            vals[i] = normalize(keyValues[i], i < keyTypes.length ? keyTypes[i] : null);
        }
        return new IndexKey(vals);
    }

    /**
     * Normalize a value held in a key column of the given type.
     *
     * <p>A jsonb is keyed by the document its text spells rather than by the text: an object's
     * members are one set however they were written down, and {@code 1} and {@code 1.0} are one
     * number, so a unique index refuses the second of them.
     */
    static Object normalize(Object val, DataType type) {
        if (type == DataType.JSONB && val instanceof String) {
            return JsonOperations.jsonbKey((String) val);
        }
        return normalize(val);
    }

    /**
     * Normalize a value for use as a HashMap key.
     * This ensures type-equivalent values produce the same hashCode and equals behavior.
     */
    static Object normalize(Object val) {
        if (val == null) return null;
        // TIMESTAMPTZ values carry no stored offset in PostgreSQL: two OffsetDateTime instances
        // representing the same instant but constructed with different offsets (e.g. one parsed
        // from a UTC-suffixed literal, another decoded from a client-bound parameter using the
        // JVM's default zone) are NOT equal per OffsetDateTime.equals()/hashCode(), even though
        // PostgreSQL would treat them as the same key. Normalize to Instant so index lookups
        // (PK/UNIQUE duplicate checks, ON CONFLICT conflict detection) compare by instant like
        // real timestamptz semantics, instead of missing genuine duplicates/conflicts.
        if (val instanceof OffsetDateTime) return ((OffsetDateTime) val).toInstant();
        if (val instanceof Number) {
            Number n = (Number) val;
            // Normalize all numeric types to BigDecimal for consistent hashing
            if (val instanceof BigDecimal) return ((BigDecimal) val).stripTrailingZeros();
            if (val instanceof Double) {
                Double d = (Double) val;
                if (d.isNaN() || d.isInfinite()) return d; // NaN/Infinity can't be BigDecimal
                return BigDecimal.valueOf(d).stripTrailingZeros();
            }
            if (val instanceof Float) {
                Float f = (Float) val;
                if (f.isNaN() || f.isInfinite()) return f.doubleValue(); // normalize Float specials to Double
                return BigDecimal.valueOf(f.doubleValue()).stripTrailingZeros();
            }
            return BigDecimal.valueOf(n.longValue());
        }
        if (val instanceof byte[]) {
            byte[] ba = (byte[]) val;
            // byte arrays don't have value-based hashCode, wrap them
            return new ByteArrayKey(ba);
        }
        return val;
    }

    /**
     * Index key: a tuple of normalized values with proper equals/hashCode. Also ordered,
     * so the range scan can walk a sorted span of the index; the order follows the
     * comparison the normalized forms already embody (numbers by value, timestamps by
     * instant, text by character).
     */
        public static final class IndexKey implements Comparable<IndexKey> {
        public final Object[] values;

        public IndexKey(Object[] values) {
            this.values = values;
        }

        @Override
        public int compareTo(IndexKey other) {
            int width = Math.min(values.length, other.values.length);
            for (int i = 0; i < width; i++) {
                int c = compareValues(values[i], other.values[i]);
                if (c != 0) return c;
            }
            return values.length - other.values.length;
        }

        /**
         * The order of two normalized key components. NULL sorts lowest — it is excluded
         * from range results anyway, so its place in the order only has to be fixed. NaN
         * sorts above every number including infinity, matching PostgreSQL's numeric
         * ordering. Mixed numeric forms (a BigDecimal beside a Double kept for NaN or
         * infinity) compare by double value, which is exact for the normalized integers
         * and correct for the specials.
         */
        static int compareValues(Object a, Object b) {
            if (a == null && b == null) return 0;
            if (a == null) return -1;
            if (b == null) return 1;
            if (a instanceof BigDecimal && b instanceof BigDecimal) {
                return ((BigDecimal) a).compareTo((BigDecimal) b);
            }
            if (a instanceof Number && b instanceof Number) {
                double da = ((Number) a).doubleValue();
                double db = ((Number) b).doubleValue();
                if (Double.isNaN(da)) return Double.isNaN(db) ? 0 : 1;
                if (Double.isNaN(db)) return -1;
                return Double.compare(da, db);
            }
            if (a instanceof String && b instanceof String) {
                return ((String) a).compareTo((String) b);
            }
            if (a instanceof Comparable) {
                @SuppressWarnings("unchecked")
                Comparable<Object> ca = (Comparable<Object>) a;
                if (a.getClass() == b.getClass()) return ca.compareTo(b);
            }
            // Different families in one key column cannot arise from a single column's
            // storage, but the order still has to be total for the skip list: fall back
            // to the class name, deterministic within one JVM.
            return a.getClass().getName().compareTo(b.getClass().getName());
        }

        /** Whether any component is null, which no range predicate can match. */
        private boolean hasNullComponent() {
            for (Object v : values) {
                if (v == null) return true;
            }
            return false;
        }

        @Override
        public int hashCode() {
            int h = 1;
            for (Object v : values) {
                if (v instanceof ByteArrayKey) {
                    ByteArrayKey bk = (ByteArrayKey) v;
                    h = 31 * h + Arrays.hashCode(bk.data);
                } else {
                    h = 31 * h + (v == null ? 0 : v.hashCode());
                }
            }
            return h;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof IndexKey)) return false;
            IndexKey other = (IndexKey) obj;
            if (values.length != other.values.length) return false;
            for (int i = 0; i < values.length; i++) {
                if (!indexValEquals(values[i], other.values[i])) return false;
            }
            return true;
        }

        private static boolean indexValEquals(Object a, Object b) {
            if (a == b) return true;
            if (a == null || b == null) return false;
            if (a instanceof BigDecimal && b instanceof BigDecimal) {
                BigDecimal bb = (BigDecimal) b;
                BigDecimal ba = (BigDecimal) a;
                return ba.compareTo(bb) == 0;
            }
            if (a instanceof ByteArrayKey && b instanceof ByteArrayKey) {
                ByteArrayKey bb = (ByteArrayKey) b;
                ByteArrayKey ba = (ByteArrayKey) a;
                return Arrays.equals(ba.data, bb.data);
            }
            return a.equals(b);
        }

        public Object[] values() { return values; }

        @Override
        public String toString() {
            return "IndexKey[values=" + java.util.Arrays.toString(values) + "]";
        }
    }

    /** Wrapper for byte[] with value-based equals/hashCode. */
        public static final class ByteArrayKey {
        public final byte[] data;

        public ByteArrayKey(byte[] data) {
            this.data = data;
        }

        @Override
        public int hashCode() { return Arrays.hashCode(data); }
        @Override
        public boolean equals(Object obj) {
            return obj instanceof ByteArrayKey && Arrays.equals(data, ((ByteArrayKey) obj).data);
        }

        public byte[] data() { return data; }

        @Override
        public String toString() {
            return "ByteArrayKey[data=" + java.util.Arrays.toString(data) + "]";
        }
    }
}
