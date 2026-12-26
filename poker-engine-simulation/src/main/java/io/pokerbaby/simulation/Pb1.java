package io.pokerbaby.simulation;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Random;

/** Seeds are per logical player. A pair's leg never enters the domain string. */
record Pb1(long deck, long a, long b) {
    static Pb1 seeds(RunConfig config, long unit, long hand) {
        String prefix = "PB1|" + config.seed() + "|" + config.mode() + "|" + unit + "|" + hand + "|";
        var digest = sha256();
        return new Pb1(seed(digest, prefix + "deck"), seed(digest, prefix + "A"), seed(digest, prefix + "B"));
    }

    private static long seed(MessageDigest digest, String text) {
        return ByteBuffer.wrap(digest.digest(text.getBytes(StandardCharsets.UTF_8))).getLong();
    }

    /** Fresh for each hand, including the second leg of a pair. */
    Streams streams() {
        return new Streams(new Random(a), new Random(b));
    }

    record Streams(Random a, Random b) {}

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
