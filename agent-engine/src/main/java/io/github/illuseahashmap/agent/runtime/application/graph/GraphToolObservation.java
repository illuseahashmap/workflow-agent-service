package io.github.illuseahashmap.agent.runtime.application.graph;

import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded original text plus explicit navigation, never a generated summary. */
final class GraphToolObservation {
    private static final int MAX_PREVIEW_FIELDS = 16;

    private GraphToolObservation() {}

    record Preview(Map<String, Object> body, List<RunMemoryContent.Page> pages) {}

    static Preview preview(ToolFact fact, int characters) {
        var pointers = new ArrayList<String>();
        if ("knowledge_search".equals(fact.toolCode())) {
            RunMemoryContent.project(List.of(fact)).stream()
                    .map(RunMemoryContent.Field::pointer)
                    .filter(p -> p.matches("/evidence/[0-9]+/text"))
                    .forEach(pointers::add);
        }
        if (pointers.isEmpty()) {
            pointers.add("");
        }
        int count = Math.min(Math.min(MAX_PREVIEW_FIELDS, pointers.size()), characters);
        int perField = characters / count;
        var pages = new ArrayList<RunMemoryContent.Page>();
        var fields = new ArrayList<Object>();
        for (int i = 0; i < count; i++) {
            String pointer = pointers.get(i);
            var page = RunMemoryContent.page(fact, pointer, 0, perField);
            pages.add(page);
            var field = new LinkedHashMap<String, Object>();
            field.put("original", page);
            if (!pointer.isEmpty()) {
                String parent = pointer.substring(0, pointer.lastIndexOf('/'));
                field.put("reference_json", RunMemoryContent.field(fact, parent + "/reference").text());
            }
            if (page.hasMore()) {
                field.put("read_next", read(fact.receiptRef(), pointer, page.end()));
            }
            fields.add(field);
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("receipt_ref", fact.receiptRef());
        body.put("tool", fact.toolCode());
        body.put("arguments_json", fact.argumentsJson());
        body.put("execution_status", "SUCCEEDED");
        body.put("original_fields", fields);
        body.put("unpreviewed_fields", pointers.size() - count);
        body.put("read_original", read(fact.receiptRef(), "", 0));
        if ("knowledge_search".equals(fact.toolCode()) && !pointers.getFirst().isEmpty()) {
            body.put("citations_json", RunMemoryContent.field(fact, "/citations").text());
            body.put("retrieval_status", RunMemoryContent.field(fact, "/status").text());
        }
        return new Preview(body, pages);
    }

    private static Map<String, Object> read(String reference, String pointer, int start) {
        var action = new LinkedHashMap<String, Object>();
        action.put("action", "READ_PAGE");
        action.put("reference", reference);
        action.put("pointer", pointer);
        action.put("startCodePoint", start);
        action.put("pageCodePoints", RunMemoryContent.CHUNK);
        return action;
    }
}
