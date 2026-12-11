package ca.waltermiller.mcpapi.buildtask.service;

import ca.waltermiller.mcpapi.buildtask.model.BuildSource;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Names for recorded NBT placements. Agents read these in dry runs, surveys and location
 * queries, so a name says what was placed ("Starlark: danish_windmill@1") rather than the
 * upload's filename ("NBT: slk_528bcf3d17c8c0fb.nbt").
 */
public final class BuildNames {

    /** Matches the builds.name column (VARCHAR(255)). */
    public static final int MAX_LENGTH = 255;
    private static final int MAX_PART = 200;

    private BuildNames() {}

    /**
     * A caller-supplied name, trimmed, with control characters removed; null when blank.
     *
     * @throws IllegalArgumentException if it is longer than {@link #MAX_LENGTH}
     */
    public static String clean(String name) {
        if (name == null) return null;
        String cleaned = name.replaceAll("\\p{Cntrl}", " ").trim();
        if (cleaned.isEmpty()) return null;
        if (cleaned.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("name exceeds " + MAX_LENGTH + " characters");
        }
        return cleaned;
    }

    /** Prefixes of names derived here; a revision re-derives these instead of inheriting them. */
    private static final String[] DERIVED_PREFIXES = {"NBT: ", "Starlark: ", "Schematic: "};

    /**
     * The name to record: the caller's, else the replaced build's when someone chose it (a
     * revision keeps its label), else one derived from the provenance, else the uploaded filename.
     */
    public static String resolve(String requested, String parentName, BuildSource provenance, String filename) {
        String name = clean(requested);
        if (name != null) return name;
        if (parentName != null && !parentName.isBlank() && !isDerived(parentName)) return parentName;
        String derived = fromProvenance(provenance);
        return derived != null ? derived : "NBT: " + filename;
    }

    static boolean isDerived(String name) {
        for (String prefix : DERIVED_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    /** "Starlark: <library ref | root component>" or "Schematic: <title | id>"; null if nothing fits. */
    static String fromProvenance(BuildSource provenance) {
        if (provenance == null) return null;
        JsonNode details = provenance.details();
        return switch (provenance.kind()) {
            case "starlark" -> prefixed("Starlark: ", firstText(details, "library", "root_component"),
                provenance.artifactId());
            case "schematic" -> prefixed("Schematic: ", firstText(details, "title"), provenance.schematicId());
            default -> null;
        };
    }

    private static String prefixed(String prefix, String label, String fallback) {
        String part = label != null ? label : fallback;
        if (part == null || part.isBlank()) return null;
        part = part.replaceAll("\\p{Cntrl}", " ").trim();
        return prefix + (part.length() > MAX_PART ? part.substring(0, MAX_PART) : part);
    }

    private static String firstText(JsonNode details, String... fields) {
        if (details == null) return null;
        for (String field : fields) {
            JsonNode value = details.get(field);
            if (value != null && value.isTextual() && !value.asText().isBlank()) return value.asText();
        }
        return null;
    }
}
