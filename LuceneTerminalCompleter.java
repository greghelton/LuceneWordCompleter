import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.search.suggest.InputIterator;
import org.apache.lucene.search.suggest.Lookup;
import org.apache.lucene.search.suggest.analyzing.AnalyzingSuggester;
import org.apache.lucene.search.suggest.analyzing.FuzzySuggester;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.BytesRef;
import org.jline.keymap.KeyMap;
import org.jline.reader.*;
import org.jline.reader.impl.DefaultParser;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

public class LuceneTerminalCompleter {

    private static final Path DEFAULT_DICT_PATH = Paths.get("/usr/share/dict/words");
    private static final double LIKELIHOOD_THRESHOLD = 0.15; // 15% threshold

    public static void main(String[] args) throws Exception {
        Path dictPath = (args.length > 0) ? Paths.get(args[0]) : DEFAULT_DICT_PATH;

        if (!Files.exists(dictPath)) {
            System.err.println("Dictionary file not found: " + dictPath.toAbsolutePath());
            System.exit(1);
        }

        System.out.print("Building Lucene FST from " + dictPath + "... ");
        long start = System.currentTimeMillis();
        FuzzySuggester suggester = buildSuggesterFromFile(dictPath);

        System.out.println("Done in " + (System.currentTimeMillis() - start) + " ms.");

        Terminal terminal = TerminalBuilder.builder()
                .system(true)
                .build();

        LineReader reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .parser(new DefaultParser())
                .completer(new LuceneThresholdCompleter(suggester, LIKELIHOOD_THRESHOLD))
                .option(LineReader.Option.AUTO_LIST, true)
                .option(LineReader.Option.AUTO_MENU, true)
                .option(LineReader.Option.LIST_ROWS_FIRST, true)
                .option(LineReader.Option.INSERT_TAB, false)
                .build();

        // Display suggestions beneath the cursor without altering typed characters
        // 1. Register insert widget
        reader.getWidgets().put("auto-suggest-insert", () -> {
            reader.callWidget(LineReader.SELF_INSERT);
            refreshSuggestions(reader);
            return true;
        });
        // Refresh suggestions when Backspace deletes a character
        // 2. Register delete widget
        reader.getWidgets().put("auto-suggest-delete", () -> {
            reader.callWidget(LineReader.BACKWARD_DELETE_CHAR);
            refreshSuggestions(reader);
            return true;
        });

        // 3. Bind keys to the registered widget names
        KeyMap<Binding> mainMap = reader.getKeyMaps().get(LineReader.MAIN);
        for (char c = 'a'; c <= 'z'; c++) {
            mainMap.bind(new Reference("auto-suggest-insert"), String.valueOf(c));
        }
        mainMap.bind(new Reference("auto-suggest-delete"), KeyMap.del());
        mainMap.bind(new Reference("auto-suggest-delete"), "\b");

        terminal.writer().println("Lucene FST CLI Ready (" + suggester.getCount() + " words loaded).");
        terminal.writer().println("Type 2+ letters to see suggestions. Press Tab (then Up/Down) to choose, Enter to accept.\n");
        terminal.flush();

        while (true) {
            try {
                String line = reader.readLine("lucene> ");
                terminal.writer().println("Submitted: " + line);
                terminal.flush();
            } catch (UserInterruptException | EndOfFileException e) {
                break;
            }
        }
            terminal.close();
        } // <-- end of main()
        
    private static void refreshSuggestions(LineReader reader) {
        String buffer = reader.getBuffer().toString();
        int lastSpace = buffer.lastIndexOf(' ');
        String currentWord = (lastSpace == -1) ? buffer : buffer.substring(lastSpace + 1);

        if (currentWord.length() >= 2) {
            reader.callWidget(LineReader.LIST_CHOICES);
        } else {
            reader.getTerminal().writer().print("\033[J");
            reader.getTerminal().flush();
        }
    }

    static class LuceneThresholdCompleter implements Completer {
        private final FuzzySuggester suggester;
        private final double minRatio;

        LuceneThresholdCompleter(FuzzySuggester suggester, double minRatio) {
            this.suggester = suggester;
            this.minRatio = minRatio;
        }

        @Override
        public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
            String word = line.word();
            if (word == null || word.length() < 2) {
                return;
            }

            try {
                List<Lookup.LookupResult> results = suggester.lookup(word, false, 15);
                if (results.isEmpty()) {
                    return;
                }

                // Re-score so exact prefix matches outrank fuzzy edit-distance matches
                List<Map.Entry<String, Long>> scored = new ArrayList<>();
                for (Lookup.LookupResult r : results) {
                    String candidateWord = r.key.toString();
                    long adjustedWeight = candidateWord.startsWith(word.toLowerCase())
                            ? r.value * 4
                            : r.value;
                    scored.add(Map.entry(candidateWord, adjustedWeight));
                }

                scored.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
                List<Map.Entry<String, Long>> topFive = scored.subList(0, Math.min(5, scored.size()));

                long totalWeight = topFive.stream().mapToLong(Map.Entry::getValue).sum();
                if (totalWeight == 0) {
                    return;
                }

                for (Map.Entry<String, Long> entry : topFive) {
                    double likelihood = (double) entry.getValue() / totalWeight;
                    if (likelihood >= minRatio) {
                        String pct = String.format("%.0f%%", likelihood * 100);
                        candidates.add(new Candidate(
                                entry.getKey(), entry.getKey(), null, pct, null, null, true
                        ));
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }

    private static FuzzySuggester buildSuggesterFromFile(Path dictFile) throws IOException {
        ByteBuffersDirectory dir = new ByteBuffersDirectory();
        StandardAnalyzer analyzer = new StandardAnalyzer();

        // Require first 2 characters to match exactly before allowing fuzzy edits
        FuzzySuggester suggester = new FuzzySuggester(
                dir,
                "suggest",
                analyzer,
                analyzer,
                AnalyzingSuggester.EXACT_FIRST | AnalyzingSuggester.PRESERVE_SEP,
                256,
                -1,
                true,
                FuzzySuggester.DEFAULT_MAX_EDITS,
                FuzzySuggester.DEFAULT_TRANSPOSITIONS,
                2, // nonFuzzyPrefix = 2 (keeps 'tr' and 'sm' intact)
                FuzzySuggester.DEFAULT_MIN_FUZZY_LENGTH,
                FuzzySuggester.DEFAULT_UNICODE_AWARE
        );

        try (Stream<String> lines = Files.lines(dictFile, StandardCharsets.UTF_8)) {
            Iterator<String> iterator = lines
                    .map(String::trim)
                    .filter(w -> w.length() >= 2 && w.chars().allMatch(Character::isLetter))
                    .map(String::toLowerCase)
                    .distinct()
                    .iterator();

            suggester.build(new InputIterator() {
                private String current;
                private long rank = 20000L;

                @Override
                public long weight() {
                    return Math.max(1L, rank--);
                }
                
                @Override
                public BytesRef next() {
                    if (iterator.hasNext()) {
                        current = iterator.next();
                        return new BytesRef(current.getBytes(StandardCharsets.UTF_8));
                    }
                    return null;
                }

                @Override
                public BytesRef payload() { return null; }

                @Override
                public boolean hasPayloads() { return false; }

                @Override
                public Set<BytesRef> contexts() { return null; }

                @Override
                public boolean hasContexts() { return false; }
            });
        }

        return suggester;
    }
}
