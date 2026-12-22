package io.github.yanglongph.cosign;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import hudson.EnvVars;
import hudson.Extension;
import hudson.ProxyConfiguration;
import hudson.Util;
import hudson.console.ConsoleLogFilter;
import hudson.console.LineTransformationOutputStream;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.Secret;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Serializable;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.util.Timer;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.jenkinsci.plugins.workflow.steps.BodyExecutionCallback;
import org.jenkinsci.plugins.workflow.steps.BodyInvoker;
import org.jenkinsci.plugins.workflow.steps.EnvironmentExpander;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * {@code withCosignTransit { sh 'cosign sign --key "$COSIGN_KEY" ...' }}
 *
 * <p>The controller logs in to Vault/OpenBao with AppRole (the secret_id never reaches the agent), hands the body a
 * short-lived token plus {@code VAULT_ADDR}, {@code TRANSIT_SECRET_ENGINE_PATH} and
 * {@code COSIGN_KEY=hashivault://<key>}, masks the token in the log and revokes it when the body ends.
 * The private key stays inside the transit engine; cosign only sends digests to {@code transit/sign}.
 */
public class CosignTransitStep extends Step implements Serializable {

    private static final long serialVersionUID = 1L;
    private static final Logger LOGGER = Logger.getLogger(CosignTransitStep.class.getName());

    private String key;
    private String credentialsId;

    @DataBoundConstructor
    public CosignTransitStep() {}

    public String getKey() {
        return key;
    }

    /** Transit key name; defaults to the global setting. */
    @DataBoundSetter
    public void setKey(String key) {
        this.key = Util.fixEmptyAndTrim(key);
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    /** Secret-text credential holding the AppRole secret_id; defaults to the global setting. */
    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    @Override
    public StepExecution start(StepContext context) {
        return new Execution(context, key, credentialsId);
    }

    static final class Execution extends StepExecution {
        private static final long serialVersionUID = 1L;
        private final String key;
        private final String credentialsId;
        private String addr;
        private Secret token;

        Execution(StepContext context, String key, String credentialsId) {
            super(context);
            this.key = key;
            this.credentialsId = credentialsId;
        }

        @Override
        public boolean start() throws Exception {
            CosignGlobalConfiguration cfg = CosignGlobalConfiguration.get();
            if (!cfg.isTransitEnabled()) {
                throw new IllegalStateException(
                        "withCosignTransit: Vault/OpenBao transit signing is disabled (Manage Jenkins → System → Cosign Agent Installer)");
            }
            if (Util.fixEmptyAndTrim(cfg.getVaultAddr()) == null || Util.fixEmptyAndTrim(cfg.getRoleId()) == null) {
                throw new IllegalStateException("withCosignTransit: Vault address or AppRole role_id not configured");
            }
            String credId =
                    credentialsId != null ? credentialsId : Util.fixEmptyAndTrim(cfg.getSecretIdCredentialsId());
            if (credId == null) {
                throw new IllegalStateException("withCosignTransit: no secret_id credential configured");
            }
            Run<?, ?> run = getContext().get(Run.class);
            StringCredentials cred = CredentialsProvider.findCredentialById(credId, StringCredentials.class, run);
            if (cred == null) {
                throw new IllegalStateException("withCosignTransit: secret-text credential '" + credId + "' not found");
            }
            CredentialsProvider.track(run, cred);
            String keyName = key != null ? key : cfg.getTransitKey();
            addr = cfg.getVaultAddr();
            String authPath = cfg.getAuthPath();
            String roleId = cfg.getRoleId();
            String transitPath = cfg.getTransitPath();
            Secret secretId = cred.getSecret();
            TaskListener listener = getContext().get(TaskListener.class);
            // HTTP off the CPS VM thread.
            Timer.get().submit(() -> {
                try {
                    token = Secret.fromString(login(addr, authPath, roleId, secretId.getPlainText()));
                    listener.getLogger()
                            .println("[withCosignTransit] " + addr + " → key hashivault://" + keyName
                                    + " (token revoked at block end)");
                    EnvVars env = new EnvVars();
                    env.put("VAULT_ADDR", addr);
                    env.put("TRANSIT_SECRET_ENGINE_PATH", transitPath);
                    env.put("COSIGN_KEY", "hashivault://" + keyName);
                    getContext()
                            .newBodyInvoker()
                            .withContexts(
                                    EnvironmentExpander.merge(
                                            getContext().get(EnvironmentExpander.class), new Expander(env, token)),
                                    BodyInvoker.mergeConsoleLogFilters(
                                            getContext().get(ConsoleLogFilter.class), new Mask(token)))
                            .withCallback(new Revoke(addr, token))
                            .start();
                } catch (Throwable t) {
                    getContext().onFailure(t);
                }
            });
            return false;
        }

        @Override
        public void stop(Throwable cause) throws Exception {
            if (token != null) {
                revoke(addr, token.getPlainText());
            }
            getContext().onFailure(cause);
        }
    }

    static HttpClient client() {
        return ProxyConfiguration.newHttpClientBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    static String login(String addr, String authPath, String roleId, String secretId)
            throws IOException, InterruptedException {
        JSONObject body = new JSONObject();
        body.put("role_id", roleId);
        body.put("secret_id", secretId);
        HttpRequest req = ProxyConfiguration.newHttpRequestBuilder(URI.create(addr + "/v1/" + authPath + "/login"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> res = client().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 200) {
            throw new IOException(
                    "Vault login " + addr + "/v1/" + authPath + "/login failed: HTTP " + res.statusCode());
        }
        JSONObject auth = JSONObject.fromObject(res.body()).optJSONObject("auth");
        String t = auth == null ? null : Util.fixEmptyAndTrim(auth.optString("client_token"));
        if (t == null) {
            throw new IOException("Vault login returned no client_token");
        }
        return t;
    }

    static void revoke(String addr, String token) {
        try {
            HttpRequest req = ProxyConfiguration.newHttpRequestBuilder(URI.create(addr + "/v1/auth/token/revoke-self"))
                    .timeout(Duration.ofSeconds(10))
                    .header("X-Vault-Token", token)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            int code =
                    client().send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (code / 100 != 2) {
                LOGGER.warning("Vault token revoke-self returned HTTP " + code);
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Vault token revoke-self failed", e);
        }
    }

    private static final class Expander extends EnvironmentExpander {
        private static final long serialVersionUID = 1L;
        private final EnvVars env;
        private final Secret token;

        Expander(EnvVars env, Secret token) {
            this.env = env;
            this.token = token;
        }

        @Override
        public void expand(EnvVars envs) {
            envs.overrideAll(env);
            envs.put("VAULT_TOKEN", token.getPlainText());
        }

        @Override
        public Set<String> getSensitiveVariables() {
            return Set.of("VAULT_TOKEN");
        }
    }

    private static final class Mask extends ConsoleLogFilter implements Serializable {
        private static final long serialVersionUID = 1L;
        private final Secret token;

        Mask(Secret token) {
            this.token = token;
        }

        @Override
        public OutputStream decorateLogger(Run build, OutputStream logger) {
            String t = token.getPlainText();
            return new LineTransformationOutputStream.Delegating(logger) {
                @Override
                protected void eol(byte[] b, int len) throws IOException {
                    String line = new String(b, 0, len, StandardCharsets.UTF_8);
                    out.write((line.contains(t) ? line.replace(t, "****") : line).getBytes(StandardCharsets.UTF_8));
                }
            };
        }
    }

    private static final class Revoke extends BodyExecutionCallback.TailCall {
        private static final long serialVersionUID = 1L;
        private final String addr;
        private final Secret token;

        Revoke(String addr, Secret token) {
            this.addr = addr;
            this.token = token;
        }

        @Override
        protected void finished(StepContext context) {
            revoke(addr, token.getPlainText());
        }
    }

    @Extension
    public static class DescriptorImpl extends StepDescriptor {
        @Override
        public String getFunctionName() {
            return "withCosignTransit";
        }

        @Override
        public String getDisplayName() {
            return "Sign with cosign using a Vault/OpenBao transit key";
        }

        @Override
        public boolean takesImplicitBlockArgument() {
            return true;
        }

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return Set.of(Run.class, TaskListener.class);
        }
    }
}
