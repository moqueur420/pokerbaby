package io.pokerbaby.simulation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.pokerbaby.simulation.Fixtures.resource;
import static org.junit.jupiter.api.Assertions.*;

class VerifyTest {
    @TempDir Path temp;

    @Test
    void verifyUsesCompletedHistoriesAndShowsVerificationStatus() throws IOException {
        String result = verify("valid/fold.json", 0);
        assertTrue(result.startsWith("handId=fold-1 "));
        assertTrue(result.contains("events=7 stacks=[9950, 10050] outcomeVerified=true"));
        assertTrue(verify("valid/unknown.json", 0).contains("outcomeVerified=false"));
        assertTrue(verify("valid/decision.json", 4).contains("INCOMPLETE_HAND"));
        assertTrue(verify("invalid/payout.json", 4).contains("$.events"));
    }

    private String verify(String resource, int expectedCode) throws IOException {
        var file = Files.write(temp.resolve("hand.json"), resource(resource));
        return CliTest.cli(expectedCode, "verify", "--input", file.toString());
    }
}
