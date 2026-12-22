package io.github.yanglongph.cosign;

import hudson.Extension;
import hudson.Util;
import hudson.model.Label;
import hudson.model.Node;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.model.GlobalConfiguration;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

/** Manage Jenkins → System → "Cosign Agent Installer". */
@Extension
@Symbol("cosignAgentInstaller")
public class CosignGlobalConfiguration extends GlobalConfiguration {

    public static final String DEFAULT_VERSION = "v3.1.7";
    public static final String DEFAULT_URL = "https://github.com/sigstore/cosign/releases/download/{version}/{asset}";
    /** sha256 of cosign v3.1.7 release assets (cosign_checksums.txt). */
    public static final String DEFAULT_CHECKSUMS =
            "51c91de4d1a42872db0067b48518175e8cb08f6c1d53c21bdc8cb1c552f53afe  cosign-linux-amd64\n";

    public static final String DEFAULT_INSTALL_DIR = "tools/cosign";

    private static final Pattern SHA_LINE = Pattern.compile("^\\s*([0-9a-fA-F]{64})\\s+\\*?(\\S+)\\s*$");
    private static final Pattern VERSION = Pattern.compile("^v?[0-9A-Za-z.\\-]+$");
    private static final Pattern INSTALL_DIR = Pattern.compile("^[A-Za-z0-9._\\-]+(/[A-Za-z0-9._\\-]+)*$");

    /** What the wrapper does about the public Sigstore services (Rekor, TSA, TUF). */
    public enum TlogMode {
        /** Probe the services (result cached 10 min); fall back to OFFLINE when unreachable. */
        AUTO,
        /** Never contact Sigstore: sign without Rekor/TSA, verify ignores tlog. */
        OFFLINE,
        /** Plain cosign, no extra flags. */
        ONLINE
    }

    private boolean enabled = true;
    private String version = DEFAULT_VERSION;
    private String downloadUrl = DEFAULT_URL;
    private String checksums = DEFAULT_CHECKSUMS;
    private String installDir = DEFAULT_INSTALL_DIR;
    private String labelExpression = "";
    private String httpsProxy = "";
    private String noProxy = "";
    private TlogMode tlogMode = TlogMode.AUTO;

    // Signing key in Vault/OpenBao transit (withCosignTransit step). Off until explicitly enabled.
    private boolean transitEnabled = false;
    private String vaultAddr = "";
    private String transitPath = "transit";
    private String transitKey = "cosign";
    private String authPath = "auth/approle";
    private String roleId = "";
    private String secretIdCredentialsId = "";

    public CosignGlobalConfiguration() {
        load();
    }

    public static CosignGlobalConfiguration get() {
        return GlobalConfiguration.all().get(CosignGlobalConfiguration.class);
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        req.bindJSON(this, json);
        save();
        CosignInstaller.installOnAllAsync("configuration saved");
        return true;
    }

    /** Whether this plugin manages cosign on the given node. */
    public boolean appliesTo(Node node) {
        if (!enabled || node == null) {
            return false;
        }
        String expr = Util.fixEmptyAndTrim(labelExpression);
        if (expr == null) {
            return true;
        }
        try {
            return Label.parseExpression(expr).matches(node);
        } catch (Exception e) {
            return false;
        }
    }

    /** sha256 for a release asset name such as {@code cosign-linux-amd64}, or null when not listed. */
    public String checksumFor(String asset) {
        if (checksums == null) {
            return null;
        }
        for (String line : checksums.split("\\R")) {
            Matcher m = SHA_LINE.matcher(line);
            if (m.matches() && m.group(2).equals(asset)) {
                return m.group(1).toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    public String urlFor(String asset) {
        return downloadUrl.replace("{version}", version).replace("{asset}", asset);
    }

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getVersion() {
        return version;
    }

    @DataBoundSetter
    public void setVersion(String version) {
        String v = Util.fixEmptyAndTrim(version);
        this.version = v != null && VERSION.matcher(v).matches() ? v : DEFAULT_VERSION;
    }

    public String getDownloadUrl() {
        return downloadUrl;
    }

    @DataBoundSetter
    public void setDownloadUrl(String downloadUrl) {
        String u = Util.fixEmptyAndTrim(downloadUrl);
        this.downloadUrl = u != null ? u : DEFAULT_URL;
    }

    public String getChecksums() {
        return checksums;
    }

    @DataBoundSetter
    public void setChecksums(String checksums) {
        this.checksums = Util.fixNull(checksums);
    }

    public String getInstallDir() {
        return installDir;
    }

    @DataBoundSetter
    public void setInstallDir(String installDir) {
        String d = Util.fixEmptyAndTrim(installDir);
        this.installDir = d != null && INSTALL_DIR.matcher(d).matches() && !d.contains("..") ? d : DEFAULT_INSTALL_DIR;
    }

    public String getLabelExpression() {
        return labelExpression;
    }

    @DataBoundSetter
    public void setLabelExpression(String labelExpression) {
        this.labelExpression = Util.fixNull(labelExpression).trim();
    }

    public String getHttpsProxy() {
        return httpsProxy;
    }

    @DataBoundSetter
    public void setHttpsProxy(String httpsProxy) {
        this.httpsProxy = Util.fixNull(httpsProxy).trim();
    }

    public String getNoProxy() {
        return noProxy;
    }

    @DataBoundSetter
    public void setNoProxy(String noProxy) {
        this.noProxy = Util.fixNull(noProxy).trim();
    }

    public TlogMode getTlogMode() {
        return tlogMode;
    }

    @DataBoundSetter
    public void setTlogMode(TlogMode tlogMode) {
        this.tlogMode = tlogMode != null ? tlogMode : TlogMode.AUTO;
    }

    public boolean isTransitEnabled() {
        return transitEnabled;
    }

    @DataBoundSetter
    public void setTransitEnabled(boolean transitEnabled) {
        this.transitEnabled = transitEnabled;
    }

    public String getVaultAddr() {
        return vaultAddr;
    }

    @DataBoundSetter
    public void setVaultAddr(String vaultAddr) {
        this.vaultAddr = Util.fixNull(vaultAddr).trim().replaceAll("/+$", "");
    }

    public String getTransitPath() {
        return transitPath;
    }

    @DataBoundSetter
    public void setTransitPath(String transitPath) {
        String v = Util.fixEmptyAndTrim(transitPath);
        this.transitPath = v != null ? v.replaceAll("^/+|/+$", "") : "transit";
    }

    public String getTransitKey() {
        return transitKey;
    }

    @DataBoundSetter
    public void setTransitKey(String transitKey) {
        String v = Util.fixEmptyAndTrim(transitKey);
        this.transitKey = v != null ? v : "cosign";
    }

    public String getAuthPath() {
        return authPath;
    }

    @DataBoundSetter
    public void setAuthPath(String authPath) {
        String v = Util.fixEmptyAndTrim(authPath);
        this.authPath = v != null ? v.replaceAll("^/+|/+$", "") : "auth/approle";
    }

    public String getRoleId() {
        return roleId;
    }

    @DataBoundSetter
    public void setRoleId(String roleId) {
        this.roleId = Util.fixNull(roleId).trim();
    }

    public String getSecretIdCredentialsId() {
        return secretIdCredentialsId;
    }

    @DataBoundSetter
    public void setSecretIdCredentialsId(String secretIdCredentialsId) {
        this.secretIdCredentialsId = Util.fixNull(secretIdCredentialsId).trim();
    }

    @POST
    public ListBoxModel doFillSecretIdCredentialsIdItems(@QueryParameter String secretIdCredentialsId) {
        if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
            return new com.cloudbees.plugins.credentials.common.StandardListBoxModel()
                    .includeCurrentValue(secretIdCredentialsId);
        }
        return new com.cloudbees.plugins.credentials.common.StandardListBoxModel()
                .includeEmptyValue()
                .includeAs(
                        hudson.security.ACL.SYSTEM2,
                        Jenkins.get(),
                        org.jenkinsci.plugins.plaincredentials.StringCredentials.class)
                .includeCurrentValue(secretIdCredentialsId);
    }

    public ListBoxModel doFillTlogModeItems() {
        ListBoxModel m = new ListBoxModel();
        m.add("AUTO – probe Sigstore, fall back to offline", "AUTO");
        m.add("OFFLINE – never contact Sigstore (air-gapped)", "OFFLINE");
        m.add("ONLINE – plain cosign", "ONLINE");
        return m;
    }

    @POST
    public FormValidation doCheckLabelExpression(@QueryParameter String value) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        if (Util.fixEmptyAndTrim(value) == null) {
            return FormValidation.ok("All nodes");
        }
        try {
            Label.parseExpression(value);
            return FormValidation.ok();
        } catch (Exception e) {
            return FormValidation.error(e.getMessage());
        }
    }

    @POST
    public FormValidation doCheckChecksums(@QueryParameter String value) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        int n = 0;
        for (String line : Util.fixNull(value).split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            if (!SHA_LINE.matcher(line).matches()) {
                return FormValidation.error("Not '<sha256>  <asset>': " + line);
            }
            n++;
        }
        return n == 0 ? FormValidation.warning("No checksums: nothing will be installed") : FormValidation.ok();
    }
}
