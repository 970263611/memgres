package com.memgres;

import com.memgres.core.Memgres;

/**
 * Development entry point for running a memgres server in the foreground. Production embedding
 * goes through {@link Memgres#builder()} directly; this class exists so the server can be started
 * from an IDE or {@code java -cp ... com.memgres.Main}.
 *
 * <p>With no arguments the server listens on 5555, the port the regression harness connects to.
 * An optional first argument overrides it, e.g. {@code com.memgres.Main 5432}.
 */
public class Main {

    /** The port the regression harness connects to when no override is given. */
    private static final int DEFAULT_PORT = 5555;

    public static void main(String[] args) {
        int port = DEFAULT_PORT;
        if (args.length > 0) {
            try {
                port = Integer.parseInt(args[0]);
            } catch (NumberFormatException bad) {
                throw new IllegalArgumentException("port must be an integer: " + args[0], bad);
            }
        }
        Memgres.builder().port(port).build().start();
    }
}
