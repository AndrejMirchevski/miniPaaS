package dev.minipaas.backend.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.minipaas.backend.app.AppValidator.ValidApp;
import dev.minipaas.backend.app.dto.CreateAppRequest;

class AppValidatorTest {

    private final AppValidator validator = new AppValidator();

    private static final String URL = "https://github.com/someone/repo.git";

    private ValidApp valid(String name, String url, String subfolder) {
        return validator.validate(new CreateAppRequest(name, url, subfolder, null));
    }

    private void assertInvalid(String name, String url, String subfolder, String field) {
        assertThatThrownBy(() -> valid(name, url, subfolder))
                .isInstanceOf(InvalidAppException.class)
                .extracting(e -> ((InvalidAppException) e).errors())
                .satisfies(errors -> assertThat(errors).containsKey(field));
    }

    // ---- name ----------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = { "demo", "a", "my-app", "app2", "a1-b2-c3", "abcdefghijklmnopqrstuvwxyz012345" /* 32 */ })
    void acceptsDnsLabelNames(String name) {
        assertThat(valid(name, URL, null).name()).isEqualTo(name);
    }

    @ParameterizedTest
    @ValueSource(strings = { "Demo", "2app", "-app", "app-", "my_app", "my.app", "my app", "ä",
            "abcdefghijklmnopqrstuvwxyz0123456" /* 33 */ })
    void rejectsInvalidNames(String name) {
        assertInvalid(name, URL, null, "name");
    }

    @ParameterizedTest
    @ValueSource(strings = { "minipaas", "registry", "traefik", "api", "dashboard" })
    void rejectsReservedNames(String name) {
        assertInvalid(name, URL, null, "name");
    }

    @Test
    void stripsSurroundingWhitespaceFromName() {
        assertThat(valid("  demo ", URL, null).name()).isEqualTo("demo");
    }

    // ---- git URL -------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = { "https://github.com/someone/repo.git", "https://github.com/someone/repo",
            "HTTPS://gitlab.example.org/group/sub/repo.git", "file:///home/andrej/minipaas", "file:/home/x/repo" })
    void acceptsHttpsAndFileUrls(String url) {
        assertThat(valid("demo", url, null).gitUrl()).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(strings = { "http://github.com/x/y.git", "ssh://git@github.com/x/y.git", "git@github.com:x/y.git",
            "git://github.com/x/y.git", "https://github.com", "https://user:secret@github.com/x/y.git",
            "https://token@github.com/x/y.git", "file://otherhost/repo", "file:relative/repo", "not a url",
            "/home/andrej/minipaas" })
    void rejectsOtherUrls(String url) {
        assertInvalid("demo", url, null, "gitUrl");
    }

    // ---- subfolder -----------------------------------------------------------------

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", ".", "./", "a/.." })
    void defaultsSubfolderToRepoRoot(String subfolder) {
        assertThat(valid("demo", URL, subfolder).subfolder()).isEqualTo(".");
    }

    @Test
    void normalizesSubfolder() {
        assertThat(valid("demo", URL, "demo-app").subfolder()).isEqualTo("demo-app");
        assertThat(valid("demo", URL, "./demo-app/").subfolder()).isEqualTo("demo-app");
        assertThat(valid("demo", URL, "apps//web/../api").subfolder()).isEqualTo("apps/api");
    }

    @ParameterizedTest
    @ValueSource(strings = { "..", "../other", "a/../../b", "/etc", "/home/andrej", "apps\\web" })
    void rejectsSubfoldersOutsideTheRepo(String subfolder) {
        assertInvalid("demo", URL, subfolder, "subfolder");
    }

    // ---- port and multiple errors --------------------------------------------------

    @Test
    void defaultsPortTo8080() {
        assertThat(valid("demo", URL, null).port()).isEqualTo(8080);
        assertThat(validator.validate(new CreateAppRequest("demo", URL, null, 3000)).port()).isEqualTo(3000);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, -1, 65536, 70000 })
    void rejectsPortsOutOfRange(int port) {
        assertThatThrownBy(() -> validator.validate(new CreateAppRequest("demo", URL, null, port)))
                .isInstanceOf(InvalidAppException.class)
                .extracting(e -> ((InvalidAppException) e).errors())
                .satisfies(errors -> assertThat(errors).containsEntry("port", "must be between 1 and 65535"));
    }

    @Test
    void reportsBadPortTogetherWithTheOtherFields() {
        assertThatThrownBy(() -> validator.validate(new CreateAppRequest("Bad_Name", "ftp://x/y", "../up", 70000)))
                .isInstanceOf(InvalidAppException.class)
                .extracting(e -> ((InvalidAppException) e).errors().keySet())
                .satisfies(keys -> assertThat(keys).containsExactly("name", "gitUrl", "subfolder", "port"));
    }

    @Test
    void reportsAllInvalidFieldsAtOnce() {
        assertThatThrownBy(() -> valid("Bad_Name", "ftp://x/y", "../up"))
                .isInstanceOf(InvalidAppException.class)
                .extracting(e -> ((InvalidAppException) e).errors().keySet())
                .satisfies(keys -> assertThat(keys).containsExactly("name", "gitUrl", "subfolder"));
    }
}
