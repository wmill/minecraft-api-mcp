package ca.waltermiller.mcpapi.buildtask.service;

import ca.waltermiller.mcpapi.buildtask.Json;
import ca.waltermiller.mcpapi.buildtask.model.BuildSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BuildNamesTest {

    private static BuildSource source(String json) throws Exception {
        return BuildSource.fromJson(Json.MAPPER.readTree(json));
    }

    @Test
    void callerNameWinsAndIsCleaned() throws Exception {
        assertThat(BuildNames.resolve("  Mill\n house ", "Old", source("{\"kind\":\"starlark\"}"), "a.nbt"))
            .isEqualTo("Mill  house");
        assertThat(BuildNames.clean("   ")).isNull();
        assertThatThrownBy(() -> BuildNames.clean("x".repeat(256))).hasMessageStartingWith("name exceeds");
    }

    @Test
    void starlarkNamesPreferTheLibraryRefThenTheRootComponent() throws Exception {
        BuildSource library = source("{\"kind\":\"starlark\",\"artifact_id\":\"slk_1\","
            + "\"details\":{\"library\":\"danish_windmill@1\",\"root_component\":\"Windmill\"}}");
        assertThat(BuildNames.resolve(null, null, library, "slk_1.nbt")).isEqualTo("Starlark: danish_windmill@1");
        BuildSource script = source("{\"kind\":\"starlark\",\"artifact_id\":\"slk_1\",\"details\":{\"root_component\":\"Windmill\"}}");
        assertThat(BuildNames.resolve(null, null, script, "slk_1.nbt")).isEqualTo("Starlark: Windmill");
        assertThat(BuildNames.resolve(null, null, source("{\"kind\":\"starlark\",\"artifact_id\":\"slk_1\"}"), "slk_1.nbt"))
            .isEqualTo("Starlark: slk_1");
    }

    @Test
    void schematicNamesUseTheTitleThenTheId() throws Exception {
        assertThat(BuildNames.resolve(null, null, source("{\"kind\":\"schematic\",\"schematic_id\":\"42\","
            + "\"details\":{\"title\":\"Stone Tower\"}}"), "42.nbt")).isEqualTo("Schematic: Stone Tower");
        assertThat(BuildNames.resolve(null, null, source("{\"kind\":\"schematic\",\"schematic_id\":\"42\"}"), "42.nbt"))
            .isEqualTo("Schematic: 42");
    }

    @Test
    void withoutProvenanceTheFilenameIsKept() throws Exception {
        assertThat(BuildNames.resolve(null, null, null, "hut.nbt")).isEqualTo("NBT: hut.nbt");
        assertThat(BuildNames.resolve(null, null, source("{\"kind\":\"upload\"}"), "hut.nbt")).isEqualTo("NBT: hut.nbt");
    }

    @Test
    void revisionsKeepAChosenNameButReDeriveAnAutomaticOne() throws Exception {
        BuildSource script = source("{\"kind\":\"starlark\",\"details\":{\"library\":\"mill@2\"}}");
        assertThat(BuildNames.resolve(null, "North mill", script, "slk.nbt")).isEqualTo("North mill");
        assertThat(BuildNames.resolve(null, "Starlark: mill@1", script, "slk.nbt")).isEqualTo("Starlark: mill@2");
        assertThat(BuildNames.resolve(null, "NBT: slk_old.nbt", script, "slk.nbt")).isEqualTo("Starlark: mill@2");
        assertThat(BuildNames.resolve("South mill", "North mill", script, "slk.nbt")).isEqualTo("South mill");
    }
}
