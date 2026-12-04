package io.jenkins.plugins.vault;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.datapipe.jenkins.vault.configuration.GlobalVaultConfiguration;
import com.datapipe.jenkins.vault.configuration.VaultConfiguration;
import com.datapipe.jenkins.vault.credentials.VaultTokenCredential;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.Secret;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class VaultWriteStepTest {

    private static final String CREDENTIALS_ID = "test-vault-token";
    private static final String VAULT_TOKEN = "test-token";

    @RegisterExtension
    static WireMockExtension vault = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private JenkinsRule jenkins;
    private VaultConfiguration config;

    @BeforeEach
    void setup(JenkinsRule jenkins) {
        this.jenkins = jenkins;
        config = new VaultConfiguration();
        config.setVaultUrl("http://localhost:" + vault.getPort());
        config.setVaultCredentialId(CREDENTIALS_ID);
        GlobalVaultConfiguration.get().setConfiguration(config);
        SystemCredentialsProvider.getInstance().getCredentials().add(new VaultTokenCredential(
                CredentialsScope.GLOBAL, CREDENTIALS_ID, "Test Token", Secret.fromString(VAULT_TOKEN)));
    }

    // ---------- descriptor ----------

    @Test
    void descriptorFunctionNameIsVaultWrite() {
        assertEquals("vaultWrite", new VaultWriteStep.DescriptorImpl().getFunctionName());
    }

    @Test
    void descriptorRequiresRunAndTaskListener() {
        Set<? extends Class<?>> context = new VaultWriteStep.DescriptorImpl().getRequiredContext();
        assertEquals(Set.of(Run.class, TaskListener.class), context);
    }

    // ---------- request and response ----------

    @Test
    void sendsNestedDataAsJsonAndReturnsKey() throws Exception {
        stubWrite("/v1/github/token", "{\"data\":{\"token\":\"ghs_minted\",\"expires_at\":\"2026-12-04T12:00:00Z\"}}");

        WorkflowRun run = runPipeline("key",
                "def repo = 'psbe'\n"
                        + "currentBuild.description = " + writeStep("github/token", "token",
                        "[org_name: 'BTLzdravtech', repositories: [\"${repo}-btl\", 'web'],"
                                + " permissions: [contents: 'read'], ttl: 600, renewable: false]"));

        assertEquals("ghs_minted", run.getDescription());
        // Lists and maps arrive as JSON, not as their toString(); GStrings as plain strings.
        vault.verify(postRequestedFor(urlEqualTo("/v1/github/token"))
                .withHeader("X-Vault-Token", equalTo(VAULT_TOKEN))
                .withRequestBody(equalToJson("{\"org_name\":\"BTLzdravtech\","
                        + "\"repositories\":[\"psbe-btl\",\"web\"],"
                        + "\"permissions\":{\"contents\":\"read\"},"
                        + "\"ttl\":600,\"renewable\":false}")));
    }

    @Test
    void returnsWholeDataMapWithoutKey() throws Exception {
        stubWrite("/v1/github/token",
                "{\"data\":{\"token\":\"t\",\"count\":3,\"ratio\":0.5,\"ok\":true,\"nested\":{\"list\":[\"x\",\"y\"]}}}");

        WorkflowRun run = runPipeline("map",
                "def r = " + writeStep("github/token", null, "[a: 'b']") + "\n"
                        + "currentBuild.description = \"${r.token}|${r.count}|${r.ratio}|${r.ok}|${r.nested.list[1]}\"");

        assertEquals("t|3|0.5|true|y", run.getDescription());
    }

    @Test
    void returnsNonStringKeyAsJavaValue() throws Exception {
        stubWrite("/v1/github/token", "{\"data\":{\"permissions\":{\"contents\":\"read\"}}}");

        WorkflowRun run = runPipeline("nested-key",
                "def p = " + writeStep("github/token", "permissions", "[a: 'b']") + "\n"
                        + "currentBuild.description = p.contents");

        assertEquals("read", run.getDescription());
    }

    @Test
    void writesWithoutData() throws Exception {
        stubWrite("/v1/sys/leases/tidy", "{}");

        WorkflowRun run = runPipeline("no-data",
                "def r = vaultWrite(path: 'sys/leases/tidy')\n"
                        + "currentBuild.description = \"size=${r.size()}\"");

        assertEquals("size=0", run.getDescription());
        vault.verify(postRequestedFor(urlEqualTo("/v1/sys/leases/tidy")));
    }

    // ---------- paths and engine versions ----------

    @Test
    void usesPathVerbatimEvenWhenGlobalEngineVersionIs2() throws Exception {
        config.setEngineVersion(2);
        stubWrite("/v1/github/token", "{\"data\":{\"token\":\"t\"}}");

        WorkflowRun run = runPipeline("verbatim",
                "currentBuild.description = " + writeStep("github/token", "token", "[a: 'b']"));

        assertEquals("t", run.getDescription());
    }

    @Test
    void engineVersion2WritesKvV2Secret() throws Exception {
        stubWrite("/v1/secret/data/app", "{\"data\":{\"version\":7}}");

        WorkflowRun run = runPipeline("kv2",
                "currentBuild.description = \"v=\" + vaultWrite(path: 'secret/app', key: 'version',"
                        + " engineVersion: '2', data: [password: 'p'])");

        assertEquals("v=7", run.getDescription());
        vault.verify(postRequestedFor(urlEqualTo("/v1/secret/data/app"))
                .withRequestBody(equalToJson("{\"data\":{\"password\":\"p\"}}", true, true)));
    }

    @Test
    void expandsMacrosInPath() throws Exception {
        stubWrite("/v1/github/token", "{\"data\":{\"token\":\"t\"}}");

        WorkflowRun run = runPipeline("macros",
                "withEnv(['MOUNT=github']) {\n"
                        + "  currentBuild.description = vaultWrite(path: '${MOUNT}/token', key: 'token', data: [a: 'b'])\n"
                        + "}");

        assertEquals("t", run.getDescription());
    }

    @Test
    void usesStepUrlAndCredentials() throws Exception {
        config.setVaultUrl("http://localhost:1");  // unreachable: the step's URL must win
        stubWrite("/v1/github/token", "{\"data\":{\"token\":\"t\"}}");

        WorkflowRun run = runPipeline("step-config",
                "currentBuild.description = vaultWrite(path: 'github/token', key: 'token', data: [a: 'b'],"
                        + " vaultUrl: 'http://localhost:" + vault.getPort() + "', credentialsId: '" + CREDENTIALS_ID + "')");

        assertEquals("t", run.getDescription());
    }

    // ---------- failures ----------

    @Test
    void failsWhenKeyMissing() throws Exception {
        stubWrite("/v1/github/token", "{\"data\":{\"token\":\"t\"}}");

        WorkflowRun run = runFailing("missing-key", writeStep("github/token", "nope", "[a: 'b']"));

        jenkins.assertLogContains("Key 'nope' not found in the response from Vault path 'github/token'", run);
    }

    @Test
    void failsWhenVaultReturns403() throws Exception {
        vault.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(403)
                .withBody("{\"errors\":[\"permission denied\"]}")));

        WorkflowRun run = runFailing("403", writeStep("github/token", "token", "[a: 'b']"));

        jenkins.assertLogContains("could not write to vault: HTTP 403 (permission denied) at path: github/token", run);
    }

    @Test
    void failsOnErrorStatusWithoutJsonBody() throws Exception {
        vault.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(500).withBody("oops")));

        WorkflowRun run = runFailing("500", writeStep("github/token", "token", "[a: 'b']"));

        jenkins.assertLogContains("could not write to vault: HTTP 500 at path: github/token", run);
        jenkins.assertLogNotContains("oops", run);
    }

    @Test
    void failsWhenDataIsNotAMap() throws Exception {
        WorkflowRun run = runFailing("not-a-map", writeStep("github/token", "token", "'text'"));

        jenkins.assertLogContains("vaultWrite: data must be a map", run);
    }

    @Test
    void failsWhenCredentialsUnknown() throws Exception {
        WorkflowRun run = runFailing("no-creds",
                "vaultWrite(path: 'github/token', data: [a: 'b'], credentialsId: 'missing')");

        jenkins.assertLogContains("Vault credentials \"missing\" not found", run);
    }

    // ---------- logging ----------

    @Test
    void logsPathButNeitherDataNorResponse() throws Exception {
        stubWrite("/v1/github/token", "{\"data\":{\"token\":\"response-secret\"}}");

        WorkflowRun run = runPipeline("log",
                "currentBuild.description = " + writeStep("github/token", "token", "[payload: 'request-secret']"));

        jenkins.assertLogContains("vaultWrite to \"github/token\"", run);
        jenkins.assertLogNotContains("request-secret", run);
        jenkins.assertLogNotContains("response-secret", run);
    }

    // ---------- helpers ----------

    private void stubWrite(String url, String responseJson) {
        vault.stubFor(post(urlEqualTo(url)).willReturn(okJson(responseJson)));
    }

    /** A vaultWrite(...) call with the test vault URL and credentials; key may be null. */
    private String writeStep(String path, String key, String data) {
        return String.format("vaultWrite(path: '%s',%s data: %s, vaultUrl: 'http://localhost:%d', credentialsId: '%s')",
                path, key == null ? "" : " key: '" + key + "',", data, vault.getPort(), CREDENTIALS_ID);
    }

    private WorkflowRun runPipeline(String jobName, String script) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, jobName);
        job.setDefinition(new CpsFlowDefinition(script, true));
        return jenkins.buildAndAssertSuccess(job);
    }

    private WorkflowRun runFailing(String jobName, String script) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, jobName);
        job.setDefinition(new CpsFlowDefinition(script, true));
        WorkflowRun run = job.scheduleBuild2(0).get();
        assertEquals(Result.FAILURE, run.getResult());
        return run;
    }
}
