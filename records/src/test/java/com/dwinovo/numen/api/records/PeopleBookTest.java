package com.dwinovo.numen.api.records;

import com.dwinovo.numen.api.db.Engine;
import com.dwinovo.numen.api.db.TestDb;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PeopleBookTest {

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aPersonIsFoundByTheirNameInAnyLetterCaseAndOnlyByTheirLatestName(Engine engine, @TempDir Path dir) throws Exception {
        try (TestDb db = new TestDb(engine, dir, PeopleBook.SCHEMA)) {
            db.run(tx -> {
                PeopleBook.put(tx, "u1", "Steve", 1);
                PeopleBook.put(tx, "u2", "Alex", 2);
            });

            assertEquals(List.of(new PeopleBook.Person("u1", "Steve")), db.read(r -> PeopleBook.find(r, "sTEVE")));
            assertEquals(List.of(), db.read(r -> PeopleBook.find(r, "Nobody")));

            db.run(tx -> PeopleBook.put(tx, "u1", "Herobrine", 3));
            assertEquals(List.of(), db.read(r -> PeopleBook.find(r, "steve")));
            assertEquals(List.of(new PeopleBook.Person("u1", "Herobrine")), db.read(r -> PeopleBook.find(r, "HEROBRINE")));
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void namesAreFetchedForASetOfIdsAndTheUnseenAreLeftOut(Engine engine, @TempDir Path dir) throws Exception {
        try (TestDb db = new TestDb(engine, dir, PeopleBook.SCHEMA)) {
            db.run(tx -> {
                PeopleBook.put(tx, "u1", "Steve", 1);
                PeopleBook.put(tx, "u2", "Alex", 2);
            });

            assertEquals(Map.of("u1", "Steve", "u2", "Alex"), db.read(r -> PeopleBook.names(r, Set.of("u1", "u2", "u3"))));
            assertEquals(Map.of(), db.read(r -> PeopleBook.names(r, Set.of())));
            assertEquals(Map.of(), db.read(r -> PeopleBook.names(r, null)));
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void namesChunksMoreThanAThousandIdsAndSkipsNullsAndDuplicates(Engine engine, @TempDir Path dir) throws Exception {
        try (TestDb db = new TestDb(engine, dir, PeopleBook.SCHEMA)) {
            int total = 1200;
            Map<String, String> expected = new HashMap<>();
            List<String> query = new ArrayList<>();
            query.add(null);
            db.run(tx -> {
                for (int i = 0; i < total; i++) {
                    String id = "u" + i;
                    String name = "Player" + i;
                    PeopleBook.put(tx, id, name, i);
                    expected.put(id, name);
                    query.add(id);
                }
            });
            query.add("u0");
            query.add("unseen");
            query.add(null);

            assertEquals(Map.of(), db.read(r -> PeopleBook.names(r, Arrays.<String>asList(null, null))));
            assertEquals(expected, db.read(r -> PeopleBook.names(r, query)));
        }
    }
}
