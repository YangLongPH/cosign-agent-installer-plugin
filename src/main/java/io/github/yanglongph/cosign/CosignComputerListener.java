package io.github.yanglongph.cosign;

import hudson.Extension;
import hudson.FilePath;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.remoting.Channel;
import hudson.slaves.ComputerListener;

/**
 * Installs before the agent accepts builds, so the first build already finds cosign.
 * A failure is logged to the agent log and never keeps the agent offline.
 */
@Extension
public class CosignComputerListener extends ComputerListener {

    @Override
    public void preOnline(Computer c, Channel channel, FilePath root, TaskListener listener) {
        Node node = c.getNode();
        if (node == null) {
            return;
        }
        try {
            CosignInstaller.install(node, root, channel, listener);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            listener.error("[cosign-agent-installer] " + e.getMessage());
        }
    }

    /** The built-in node never goes through preOnline. */
    @Initializer(after = InitMilestone.JOB_CONFIG_ADAPTED)
    public static void onStartup() {
        CosignInstaller.installOnAllAsync("startup");
    }
}
