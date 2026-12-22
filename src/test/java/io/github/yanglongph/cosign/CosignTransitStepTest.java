package io.github.yanglongph.cosign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.sun.net.httpserver.HttpServer;
import hudson.Functions;
import hudson.model.Result;
import hudson.slaves.DumbSlave;
import hudson.util.Secret;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class CosignTransitStepTest {

    private static final String TOKEN = "s.fake-token-8d1f2c";

    @TempDir
    Path mirror;

    private JenkinsRule j;
    private HttpServer vault;
    private final AtomicInteger logins = new AtomicInteger();
    private final AtomicInteger revokes = new AtomicInteger();

    @BeforeEach
    void setUp(JenkinsRule j) throws Exception {
        this.j = j;
        vault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vault.createContext("/v1/auth/approle/login", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean ok = body.contains("\"role_id\":\"jenkins\"") && body.contains("\"secret_id\":\"good-secret\"");
            byte[] out = (ok ? "{\"auth\":{\"client_token\":\"" + TOKEN + "\"}}" : "{\"errors\":[\"invalid\"]}")
                    .getBytes(StandardCharsets.UTF_8);
            logins.incrementAndGet();
            ex.sendResponseHeaders(ok ? 200 : 400, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        vault.createContext("/v1/auth/token/revoke-self", ex -> {
            if (TOKEN.equals(ex.getRequestHeaders().getFirst("X-Vault-Token"))) {
                revokes.incrementAndGet();
            }
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        vault.start();

        CosignGlobalConfiguration cfg = CosignGlobalConfiguration.get();
        cfg.setEnabled(false);
        cfg.setTransitEnabled(true);
        cfg.setVaultAddr("http://127.0.0.1:" + vault.getAddress().getPort());
        cfg.setTransitKey("cosign-test");
        cfg.setRoleId("jenkins");
        cfg.setSecretIdCredentialsId("bao-secret-id");
        addSecret("bao-secret-id", "good-secret");
    }

    @AfterEach
    void tearDown() {
        if (vault != null) {
            vault.stop(0);
        }
    }

    private void addSecret(String id, String value) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(CredentialsScope.GLOBAL, id, id, Secret.fromString(value)));
    }

    private WorkflowRun run(String script, Result expected) throws Exception {
        WorkflowJob p = j.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition(script, true));
        return j.assertBuildStatus(expected, p.scheduleBuild2(0));
    }

    @Test
    void exposesKeyAndShortLivedTokenThenRevokes() throws Exception {
        assumeTrue(!Functions.isWindows());
        WorkflowRun b = run(
                "node { withCosignTransit { sh 'echo key=$COSIGN_KEY path=$TRANSIT_SECRET_ENGINE_PATH addr=$VAULT_ADDR; echo tok=$VAULT_TOKEN' } }",
                Result.SUCCESS);
        j.assertLogContains("key=hashivault://cosign-test path=transit addr=http://127.0.0.1:", b);
        j.assertLogContains("tok=****", b);
        j.assertLogNotContains(TOKEN, b);
        assertEquals(1, logins.get());
        assertEquals(1, revokes.get());
    }

    @Test
    void stepArgumentsOverrideDefaults() throws Exception {
        assumeTrue(!Functions.isWindows());
        addSecret("other", "good-secret");
        WorkflowRun b = run(
                "node { withCosignTransit(key: 'release', credentialsId: 'other') { sh 'echo key=$COSIGN_KEY' } }",
                Result.SUCCESS);
        j.assertLogContains("key=hashivault://release", b);
    }

    @Test
    void revokesEvenWhenBodyFails() throws Exception {
        run("node { withCosignTransit { error 'boom' } }", Result.FAILURE);
        assertEquals(1, revokes.get());
    }

    @Test
    void disabledByDefaultFailsClearly() throws Exception {
        CosignGlobalConfiguration.get().setTransitEnabled(false);
        WorkflowRun b = run("withCosignTransit { echo 'never' }", Result.FAILURE);
        j.assertLogContains("transit signing is disabled", b);
        j.assertLogNotContains("never", b);
        assertEquals(0, logins.get());
    }

    @Test
    void badSecretFailsWithoutRunningBody() throws Exception {
        CosignGlobalConfiguration.get().setSecretIdCredentialsId("bad");
        addSecret("bad", "wrong");
        WorkflowRun b = run("withCosignTransit { echo 'never' }", Result.FAILURE);
        j.assertLogContains("HTTP 400", b);
        j.assertLogNotContains("never", b);
    }

    /**
     * End to end with a real OpenBao/Vault and a real cosign binary. Runs only when given:
     * COSIGN_E2E_BIN, BAO_E2E_ADDR, BAO_E2E_ROLE_ID, BAO_E2E_SECRET_ID, BAO_E2E_KEY.
     */
    @Test
    void realOpenBaoSignAndVerify() throws Exception {
        String bin = System.getenv("COSIGN_E2E_BIN");
        String addr = System.getenv("BAO_E2E_ADDR");
        assumeTrue(bin != null && addr != null && !Functions.isWindows(), "e2e env not set");
        vault.stop(0);
        vault = null;

        String asset = new CosignInstaller.DetectPlatform().call().asset;
        Files.copy(Path.of(bin), mirror.resolve(asset));
        CosignGlobalConfiguration cfg = CosignGlobalConfiguration.get();
        cfg.setEnabled(true);
        cfg.setVersion("e2e");
        cfg.setDownloadUrl(mirror.toUri() + "{asset}");
        cfg.setChecksums(CosignInstaller.sha256(mirror.resolve(asset).toFile()) + "  " + asset + "\n");
        cfg.setTlogMode(CosignGlobalConfiguration.TlogMode.OFFLINE);
        cfg.setVaultAddr(addr);
        cfg.setRoleId(System.getenv("BAO_E2E_ROLE_ID"));
        cfg.setTransitKey(System.getenv("BAO_E2E_KEY"));
        addSecret("e2e-secret", System.getenv("BAO_E2E_SECRET_ID"));
        cfg.setSecretIdCredentialsId("e2e-secret");

        DumbSlave agent = j.createOnlineSlave();
        WorkflowRun b = run(
                "node('" + agent.getNodeName() + "') {\n"
                        + "  writeFile file: 'artifact.txt', text: 'hello transit'\n"
                        + "  withCosignTransit {\n"
                        + "    sh 'cosign sign-blob --key \"$COSIGN_KEY\" --bundle artifact.bundle --yes artifact.txt'\n"
                        + "    sh 'cosign public-key --key \"$COSIGN_KEY\" > pub.pem'\n"
                        + "  }\n"
                        + "  sh 'unset VAULT_TOKEN; cosign verify-blob --key pub.pem --bundle artifact.bundle artifact.txt'\n"
                        + "  sh 'echo tampered > artifact.txt; ! cosign verify-blob --key pub.pem --bundle artifact.bundle artifact.txt'\n"
                        + "}",
                Result.SUCCESS);
        j.assertLogContains("Verified OK", b);
    }
}
