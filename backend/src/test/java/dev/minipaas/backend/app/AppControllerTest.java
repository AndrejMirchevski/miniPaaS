package dev.minipaas.backend.app;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

import io.fabric8.kubernetes.client.KubernetesClientException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;

import dev.minipaas.backend.build.BuildRepository;
import dev.minipaas.backend.build.LocalImages;
import dev.minipaas.backend.k8s.AppRuntime;
import dev.minipaas.backend.k8s.KubeAppCleaner;
import dev.minipaas.backend.k8s.KubernetesUnreachableException;
import dev.minipaas.backend.k8s.NoPodException;
import dev.minipaas.backend.k8s.PodLogService;
import dev.minipaas.backend.k8s.PodLogUnavailableException;
import dev.minipaas.backend.k8s.RuntimeState;
import dev.minipaas.backend.k8s.RuntimeStatusService;

@SpringBootTest
@AutoConfigureMockMvc
class AppControllerTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    AppRepository apps;

    @Autowired
    BuildRepository builds;

    /** Never ask the real cluster from these tests. */
    @MockitoBean
    RuntimeStatusService runtime;

    @MockitoBean
    PodLogService podLogs;

    /** Deleting an app must not touch the real cluster or Docker either. */
    @MockitoBean
    KubeAppCleaner kubeCleaner;

    @MockitoBean
    LocalImages localImages;

    /** The in-memory DB is shared by all test classes in this JVM: delete builds (FK) before apps. */
    @BeforeEach
    void emptyDatabase() {
        builds.deleteAll();
        apps.deleteAll();
        when(runtime.status(anyString())).thenReturn(AppRuntime.notDeployed());
        when(runtime.statusOfAll()).thenReturn(Map.of());
    }

    static AppRuntime running() {
        return new AppRuntime(RuntimeState.RUNNING, "localhost:5000/demo:b3", 1, 1,
                List.of(new AppRuntime.PodInfo("demo-abc", 3L, "Running", true, 0, null, false, null)), null);
    }

    @Test
    void appShowsItsRuntimeFromK3s() throws Exception {
        registerDemo().andExpect(status().isCreated());
        when(runtime.status("demo")).thenReturn(running());

        mvc.perform(get("/api/apps/demo"))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.runtime.state").value("RUNNING"))
                .andExpect(jsonPath("$.runtime.image").value("localhost:5000/demo:b3"))
                .andExpect(jsonPath("$.runtime.ready").value(1))
                .andExpect(jsonPath("$.runtime.pods[0].name").value("demo-abc"))
                .andExpect(jsonPath("$.runtime.pods[0].build").value(3));
    }

    @Test
    void listAsksK3sOnceForAllApps() throws Exception {
        registerDemo().andExpect(status().isCreated());
        register("""
                {"name": "other", "gitUrl": "https://github.com/x/other.git"}""").andExpect(status().isCreated());
        when(runtime.statusOfAll()).thenReturn(Map.of("demo", running()));

        mvc.perform(get("/api/apps"))
                .andExpect(jsonPath("$[0].name").value("demo"))
                .andExpect(jsonPath("$[0].status").value("RUNNING"))
                .andExpect(jsonPath("$[1].status").value("NOT_DEPLOYED"))
                .andExpect(jsonPath("$[1].runtime.state").value("NOT_DEPLOYED"));
        verify(runtime, never()).status(anyString());
    }

    @Test
    void listStillWorksWhenK3sIsDown() throws Exception {
        registerDemo().andExpect(status().isCreated());
        when(runtime.statusOfAll()).thenThrow(new KubernetesUnreachableException(
                "Kubernetes API not reachable: Connection refused", null));

        mvc.perform(get("/api/apps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("UNKNOWN"))
                .andExpect(jsonPath("$[0].runtime.message").value(containsString("Connection refused")));
    }

    @Test
    void podLogTailIsPlainTextAndNamesThePod() throws Exception {
        registerDemo().andExpect(status().isCreated());
        when(podLogs.tail("demo", 50, false)).thenReturn(new PodLogService.Tail(
                new PodLogService.PodRef("demo-abc", 3L), "line 1\nline 2\n"));

        mvc.perform(get("/api/apps/demo/logs?tail=50"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(header().string("X-Minipaas-Pod", "demo-abc"))
                .andExpect(content().string("line 1\nline 2\n"));
        when(podLogs.tail("demo", 200, true)).thenReturn(new PodLogService.Tail(
                new PodLogService.PodRef("demo-abc", 3L), "boom\n"));
        mvc.perform(get("/api/apps/demo/logs?previous=true&follow=false"))
                .andExpect(content().string("boom\n"));
    }

    @Test
    void podLogErrors() throws Exception {
        registerDemo().andExpect(status().isCreated());
        mvc.perform(get("/api/apps/nope/logs")).andExpect(status().isNotFound());
        mvc.perform(get("/api/apps/demo/logs?tail=0")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.tail").value("must be between 1 and 10000"));
        mvc.perform(get("/api/apps/demo/logs?tail=10001")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/apps/demo/logs?follow=true&previous=true")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.previous").exists());

        when(podLogs.tail(eq("demo"), anyInt(), anyBoolean())).thenThrow(new NoPodException("demo"));
        mvc.perform(get("/api/apps/demo/logs")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("App 'demo' has no pod: it isn't deployed"));
    }

    @Test
    void podLogNotAvailableYetOrK3sDown() throws Exception {
        registerDemo().andExpect(status().isCreated());
        when(podLogs.tail(eq("demo"), anyInt(), anyBoolean()))
                .thenThrow(new PodLogUnavailableException("container \"app\" is waiting to start: ContainerCreating",
                        new KubernetesClientException("x")))
                .thenThrow(new KubernetesUnreachableException("Kubernetes API not reachable: Connection refused", null));
        mvc.perform(get("/api/apps/demo/logs")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("waiting to start")));
        mvc.perform(get("/api/apps/demo/logs")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value(containsString("is k3s running?")));
    }

    @Test
    void registeringDoesNotAskK3s() throws Exception {
        registerDemo().andExpect(status().isCreated()).andExpect(jsonPath("$.runtime.state").value("NOT_DEPLOYED"));
        verifyNoInteractions(runtime);
    }

    private ResultActions register(String json) throws Exception {
        return mvc.perform(post("/api/apps").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions registerDemo() throws Exception {
        return register("""
                {"name": "demo", "gitUrl": "file:///home/andrej/minipaas", "subfolder": "./demo-app/"}""");
    }

    @Test
    void registersAppWithDefaults() throws Exception {
        registerDemo()
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/apps/demo"))
                .andExpect(jsonPath("$.name").value("demo"))
                .andExpect(jsonPath("$.gitUrl").value("file:///home/andrej/minipaas"))
                .andExpect(jsonPath("$.subfolder").value("demo-app"))
                .andExpect(jsonPath("$.port").value(8080))
                .andExpect(jsonPath("$.url").value("http://demo.localhost"))
                .andExpect(jsonPath("$.status").value("NOT_DEPLOYED"))
                .andExpect(jsonPath("$.createdAt").isString());
    }

    @Test
    void listsAppsSortedByName() throws Exception {
        register("""
                {"name": "zeta", "gitUrl": "https://github.com/x/zeta.git", "port": 3000}""")
                .andExpect(status().isCreated());
        registerDemo().andExpect(status().isCreated());

        mvc.perform(get("/api/apps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].name").value("demo"))
                .andExpect(jsonPath("$[1].name").value("zeta"))
                .andExpect(jsonPath("$[1].subfolder").value("."))
                .andExpect(jsonPath("$[1].port").value(3000));
    }

    @Test
    void getsOneApp() throws Exception {
        registerDemo();
        mvc.perform(get("/api/apps/demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("http://demo.localhost"));
    }

    @Test
    void unknownAppIs404Problem() throws Exception {
        mvc.perform(get("/api/apps/nope"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("App 'nope' not found"));
    }

    @Test
    void duplicateNameIs409() throws Exception {
        registerDemo().andExpect(status().isCreated());
        registerDemo()
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("App 'demo' already exists"));
    }

    @Test
    void invalidInputIs400WithFieldErrors() throws Exception {
        register("""
                {"name": "Bad_Name", "gitUrl": "https://user:pw@github.com/x/y.git", "subfolder": "../up"}""")
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title").value("Validation failed"))
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.gitUrl").value("must not contain credentials"))
                .andExpect(jsonPath("$.errors.subfolder").exists());
    }

    @Test
    void missingFieldsAndBadPortAre400() throws Exception {
        // all fields in one answer: a bad port must not hide the other errors (dashboard form)
        register("""
                {"name": "", "subfolder": "../x", "port": 70000}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.gitUrl").exists())
                .andExpect(jsonPath("$.errors.subfolder").exists())
                .andExpect(jsonPath("$.errors.port").value("must be between 1 and 65535"));
    }

    @Test
    void malformedJsonIs400() throws Exception {
        register("{not json").andExpect(status().isBadRequest());
    }

    @Test
    void deletesApp() throws Exception {
        registerDemo();
        mvc.perform(delete("/api/apps/demo")).andExpect(status().isNoContent());
        mvc.perform(get("/api/apps/demo")).andExpect(status().isNotFound());
        mvc.perform(delete("/api/apps/demo")).andExpect(status().isNotFound());
        org.mockito.Mockito.verify(kubeCleaner).delete("demo");
        org.mockito.Mockito.verify(localImages).remove("demo");
    }

    @Test
    void deleteWithK3sDownIs503AndKeepsTheApp() throws Exception {
        registerDemo();
        org.mockito.Mockito.when(kubeCleaner.delete("demo"))
                .thenThrow(new KubernetesUnreachableException("Kubernetes API at x not reachable: refused", null));
        mvc.perform(delete("/api/apps/demo"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value(containsString("not reachable")));
        mvc.perform(get("/api/apps/demo")).andExpect(status().isOk());
        org.mockito.Mockito.verifyNoInteractions(localImages);
    }

    @Test
    void errorResponsesDoNotLeakStackTraces() throws Exception {
        register("{not json")
                .andExpect(content().string(not(containsString("Exception"))));
    }
}
