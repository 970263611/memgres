package com.memgres.engine;

/**
 * Wrapper for regcollation values that holds both the OID and the collation name.
 *
 * <p>A collation reference is an OID alias in PostgreSQL: it prints as the name but is
 * compared and cast as the number, the same way a regclass or a regnamespace is. Keeping only
 * the written text let {@code 'C'::regcollation} print C yet made {@code ::oid} try to read C
 * as a number, so a catalog dump that pinned a collation by OID could not round-trip.
 */
public final class RegcollationValue {
    public final int oid;
    public final String name;

    public RegcollationValue(int oid, String name) {
        this.oid = oid;
        this.name = name;
    }

    @Override
    public String toString() {
        return name; // Display as the written collation name (PG behavior)
    }

    @Override
    public boolean equals(Object obj) {
        if (obj instanceof RegcollationValue) return oid == ((RegcollationValue) obj).oid;
        if (obj instanceof Number) return oid == ((Number) obj).intValue();
        if (obj instanceof String) return name.equalsIgnoreCase((String) obj);
        return false;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(oid);
    }

    public int oid() { return oid; }
    public String name() { return name; }
}
