package com.adventuregame.service;

import com.adventuregame.TestData;
import com.adventuregame.service.LibraryService.BookSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LibraryServiceTest {
    private static final String GOOD_BOOK = """
            {
              "title": "Good Book",
              "author": "Someone",
              "genre": "Fantasy",
              "description": "A book that describes itself.",
              "sections": [
                { "id": 1, "text": "Start.", "type": "BEGIN",
                  "options": [ { "description": "Go", "gotoId": 2 },
                               { "description": "Dive", "gotoId": 3,
                                 "consequence": { "type": "LOSE_HEALTH", "value": "4", "text": "Cold." } } ] },
                { "id": 2, "text": "Won.", "type": "END" },
                { "id": 3, "text": "Lost.", "type": "END", "outcome": "ENDING" }
              ]
            }
            """;

    private static final String BOOK_WITHOUT_DESCRIPTION = GOOD_BOOK
            .replace("\"genre\": \"Fantasy\",", "").replace("\"description\": \"A book that describes itself.\",", "");

    @TempDir Path folder;
    private final ObjectMapper json = JsonMapper.builder().build();

    /** Books are read when the service is created, so a test writes its files first. */
    private LibraryService library() {
        return new LibraryService(TestData.props(folder.toString()), json);
    }

    private Path write(String name, String content) throws Exception {
        return Files.writeString(folder.resolve(name), content);
    }

    @Test
    void listsAValidBookWithTheDetailsFromItsFile() throws Exception {
        write("good-book.json", GOOD_BOOK);

        BookSummary book = library().list().getFirst();

        assertThat(book.id()).isEqualTo("good-book");
        assertThat(book.title()).isEqualTo("Good Book");
        assertThat(book.author()).isEqualTo("Someone");
        assertThat(book.genre()).isEqualTo("Fantasy");
        assertThat(book.description()).isEqualTo("A book that describes itself.");
        assertThat(book.sections()).isEqualTo(3);
        assertThat(book.difficulty()).isIn("Easy", "Medium", "Hard", "Very Hard");
    }

    @Test
    void skipsFilesThatAreNotValidBooks() throws Exception {
        write("good-book.json", GOOD_BOOK);
        write("broken-link.json", GOOD_BOOK.replace("\"gotoId\": 3", "\"gotoId\": 99"));
        write("no-begin.json", GOOD_BOOK.replace("\"type\": \"BEGIN\"", "\"type\": \"NODE\""));
        write("two-begins.json", GOOD_BOOK.replace("\"id\": 2, \"text\": \"Won.\", \"type\": \"END\"", "\"id\": 2, \"text\": \"Won.\", \"type\": \"BEGIN\", \"options\": [ { \"description\": \"Back\", \"gotoId\": 1 } ]"));
        write("no-end.json", GOOD_BOOK
                .replace("\"id\": 2, \"text\": \"Won.\", \"type\": \"END\"", "\"id\": 2, \"text\": \"Won.\", \"options\": [ { \"description\": \"Back\", \"gotoId\": 1 } ]")
                .replace("\"id\": 3, \"text\": \"Lost.\", \"type\": \"END\", \"outcome\": \"ENDING\"", "\"id\": 3, \"text\": \"Lost.\", \"options\": [ { \"description\": \"Back\", \"gotoId\": 1 } ]"));
        write("dead-end.json", GOOD_BOOK.replace("\"id\": 2, \"text\": \"Won.\", \"type\": \"END\"", "\"id\": 2, \"text\": \"Won.\", \"type\": \"NODE\""));
        write("no-win.json", GOOD_BOOK.replace("\"id\": 2, \"text\": \"Won.\", \"type\": \"END\"", "\"id\": 2, \"text\": \"Won.\", \"type\": \"END\", \"outcome\": \"ENDING\""));
        write("duplicate-id.json", GOOD_BOOK.replace("\"id\": 3", "\"id\": 2").replace("\"gotoId\": 3", "\"gotoId\": 2"));
        write("not-json.json", "this is not json");
        write("notes.txt", GOOD_BOOK);

        assertThat(library().list()).extracting(BookSummary::id).containsExactly("good-book");
    }

    @Test
    void aBookWithoutAGenreIsListedUnderLibrary() throws Exception {
        write("plain.json", GOOD_BOOK.replace("\"genre\": \"Fantasy\",", ""));

        assertThat(library().list().getFirst().genre()).isEqualTo("Library");
    }

    @Test
    void opensABookAtItsBeginSection() throws Exception {
        write("good-book.json", GOOD_BOOK);

        LibraryService.Started started = library().open("good-book");

        assertThat(started.startId()).isEqualTo(1);
        assertThat(started.adventure().title()).isEqualTo("Good Book");
        assertThat(started.adventure().genre()).isEqualTo("Fantasy");
        assertThat(started.adventure().sections()).hasSize(3);
    }

    private static void awaitText(Path file, String text) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (!Files.readString(file).contains(text)) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("The file was not updated: " + Files.readString(file));
            Thread.sleep(50);
        }
    }
}
