package com.memgres.engine;

/**
 * How the hexadecimal digits of a hardware address may be grouped.
 *
 * <p>PostgreSQL does not have a rule here so much as a list: the digits may be written all
 * together, or in twos, or in a handful of other groupings, and each grouping is spelled out in
 * its input function. Reading the separators and accepting whatever they produced admitted
 * groupings no server takes, and matching only a few of them by hand refused four spellings the
 * documentation lists.
 */
final class MacaddrGrouping {

    private MacaddrGrouping() {
    }

    /**
     * The bytes an address literal names.
     *
     * @param digits how many hexadecimal digits the address has in total
     * @param groupings the group sizes each accepted spelling has, in order
     * @return the bytes, or {@code null} where the literal is not one of the spellings
     */
    static byte[] read(String input, String typeName, int digits, int[][] groupings) {
        return read(input, typeName, digits, groupings, false);
    }

    /**
     * Same as {@link #read(String, String, int, int[][])}, but {@code shortGroups} follows
     * PostgreSQL's macaddr input function, which scans octets with {@code %x} and therefore
     * accepts a single hex digit where a group would normally have two ("0:00:1:00:0:00").
     * macaddr8 scans with {@code %2x} and keeps the strict two-digit rule.
     *
     * @param input the address literal
     * @param typeName the type name used in errors (macaddr or macaddr8)
     * @param digits how many hexadecimal digits the address has in total
     * @param groupings the group sizes each accepted spelling has, in order
     * @param shortGroups whether one-digit octets are accepted in a two-digit grouping
     * @return the bytes, or {@code null} where the literal is not one of the spellings
     */
    static byte[] read(String input, String typeName, int digits, int[][] groupings,
                       boolean shortGroups) {
        if (input == null) return null;
        String s = input.trim().toLowerCase(java.util.Locale.ROOT);
        // A group written with a sign is a number out of range rather than a spelling this does
        // not know: PostgreSQL reads it, finds it is not a byte, and says so.
        for (int i = 1; i < s.length(); i++) {
            char before = s.charAt(i - 1);
            char c = s.charAt(i);
            if ((c == '-' || c == '+') && (before == ':' || before == '-' || before == '.')) {
                throw new MemgresException("invalid octet value in \"" + typeName
                        + "\" value: \"" + input + "\"", "22003");
            }
        }
        // One kind of separator throughout, and it separates rather than surrounds.
        char separator = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':' || c == '-' || c == '.') {
                if (separator != 0 && c != separator) return null;
                separator = c;
            } else if (Character.digit(c, 16) < 0) {
                return null;
            }
        }
        String[] parts = separator == 0
                ? new String[]{s} : s.split(java.util.regex.Pattern.quote(String.valueOf(separator)), -1);
        for (int[] grouping : groupings) {
            if (grouping.length != parts.length) continue;
            // PostgreSQL scans the four-digit groupings with "%2x%2x" followed by a
            // literal '.' or '-' — never ':'. A colon-separated four-digit group such
            // as "0800:2b01:0203" is therefore invalid, even though a colon is legal
            // between one- or two-digit bytes and between six-digit halves.
            if (separator == ':' && grouping.length > 0 && grouping[0] == 4) continue;
            // PostgreSQL's colon/dash-separated macaddr form scans each byte with %x, so only
            // the 2-digit grouping of a six-group address admits a one-digit octet. The 4- and
            // 6-digit groupings are scanned with %2x/%4x and stay exact (e.g. 0800:2b01:0203
            // is rejected because %2x reads only two digits per field). Computed once so the
            // length check and the zero padding below cannot disagree on the rule.
            boolean[] allowsShort = new boolean[grouping.length];
            for (int i = 0; i < grouping.length; i++) {
                allowsShort[i] = shortGroups && grouping[i] == 2 && grouping.length == 6;
            }
            boolean fits = true;
            for (int i = 0; i < grouping.length; i++) {
                int len = parts[i].length();
                boolean matches = allowsShort[i] ? (len >= 1 && len <= 2) : (len == grouping[i]);
                if (!matches) {
                    fits = false;
                    break;
                }
            }
            if (!fits) continue;
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (allowsShort[i] && part.length() < grouping[i]) {
                    // %x reads a one-digit octet and stores it as a byte: "0" means 00.
                    for (int p = part.length(); p < grouping[i]; p++) hex.append('0');
                }
                hex.append(part);
            }
            if (hex.length() != digits && hex.length() != 12 && hex.length() != 16) return null;
            byte[] out = new byte[hex.length() / 2];
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        }
        return null;
    }
}
