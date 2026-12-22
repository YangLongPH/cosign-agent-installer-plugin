package io.github.yanglongph.cosign;

import hudson.EnvVars;
import hudson.Extension;
import hudson.FilePath;
import hudson.model.AbstractBuild;
import hudson.model.Computer;
import hudson.model.EnvironmentContributor;
import hudson.model.Node;
import hudson.model.Run;
import hudson.model.TaskListener;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepEnvironmentContributor;

/** Prepends {@code <node root>/<installDir>/bin} to PATH, so Jenkinsfiles just call {@code cosign}. */
final class CosignPath {

    private CosignPath() {}

    static void contribute(Node node, EnvVars envs) {
        CosignGlobalConfiguration cfg = CosignGlobalConfiguration.get();
        if (cfg == null || node == null || !cfg.appliesTo(node)) {
            return;
        }
        FilePath root = node.getRootPath();
        if (root != null) {
            envs.override(
                    "PATH+COSIGN_AGENT_INSTALLER",
                    root.child(cfg.getInstallDir()).child("bin").getRemote());
        }
    }

    /** Pipeline steps inside {@code node {}}. */
    @Extension(optional = true)
    public static class Steps extends StepEnvironmentContributor {
        @Override
        public void buildEnvironmentFor(StepContext context, EnvVars envs, TaskListener listener)
                throws java.io.IOException, InterruptedException {
            Computer c = context.get(Computer.class);
            if (c != null) {
                contribute(c.getNode(), envs);
            }
        }
    }

    /** Freestyle and other AbstractBuild jobs. */
    @Extension
    public static class Builds extends EnvironmentContributor {
        @Override
        public void buildEnvironmentFor(Run r, EnvVars envs, TaskListener listener) {
            if (r instanceof AbstractBuild<?, ?> b) {
                contribute(b.getBuiltOn(), envs);
            }
        }
    }
}
