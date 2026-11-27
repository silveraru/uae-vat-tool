package ae.vattool.ingestion;

import java.util.Iterator;
import java.util.Map;

/**
 * One row of a load in template form, with the number it is recorded under. For a template file that is its
 * place among the data rows. For a client's own file it is the row number in the client's sheet, so a rejected
 * row can be found in the file the client sent.
 */
public record SourceRow(int rowNo, Map<String, String> values) {

    /** Numbers rows 1, 2, 3 as they come, which is how template files and API payloads are numbered. */
    public static Iterable<SourceRow> numbered(Iterable<Map<String, String>> rows) {
        return () -> new Iterator<>() {
            private final Iterator<Map<String, String>> it = rows.iterator();
            private int next = 1;

            @Override
            public boolean hasNext() {
                return it.hasNext();
            }

            @Override
            public SourceRow next() {
                return new SourceRow(next++, it.next());
            }
        };
    }
}
