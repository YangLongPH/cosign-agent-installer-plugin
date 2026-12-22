package io.github.yanglongph.cosign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.FilePath;
import hudson.Functions;
import hudson.model.Result;
import hudson.slaves.DumbSlave;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class CosignInstallerTest {

    @TempDir
    Path mirror;

    private JenkinsRule j;
    private String asset;
    private String sha;

    @BeforeEach
    void setUp(JenkinsRule j) throws Exception {
        assumeTrue(!Functions.isWindows(), "wrapper tests need a POSIX shell");
        this.j = j;
        asset = new CosignInstaller.DetectPlatform().call().asset;
        assumeTrue(asset != null);
        // Stands in for the cosign binary: prints a version and echoes its arguments.
        Path fake = mirror.resolve(asset);
        Files.writeString(
                fake, "#!/bin/sh\necho 'GitVersion:    v9.9.9-test'\necho \"ARGS: $*\"\n", StandardCharsets.UTF_8);
        sha = CosignInstaller.sha256(fake.toFile());

        CosignGlobalConfiguration cfg = CosignGlobalConfiguration.get();
        cfg.setVersion("v9.9.9");
        cfg.setDownloadUrl(mirror.toUri() + "{asset}");
        cfg.setChecksums(sha + "  " + asset + "\n");
        cfg.setTlogMode(CosignGlobalConfiguration.TlogMode.OFFLINE);
    }

    private FilePath base(DumbSlave agent) {
        return agent.getRootPath().child("tools/cosign");
    }

    @Test
    void installsOnConnectAndPipelineFindsCosign() throws Exception {
        DumbSlave agent = j.createOnlineSlave();
        FilePath real = base(agent).child("v9.9.9/cosign");
        assertTrue(real.exists());
        assertEquals(sha, real.act(new CosignInstaller.Sha256()));
        assertTrue(base(agent).child("bin/cosign").readToString().contains(Wrapper.MARKER));

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "node('" + agent.getNodeName() + "') { sh 'cosign version'; sh 'cosign sign --key k img' }", true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("v9.9.9-test", b);
        j.assertLogContains("ARGS: sign --use-signing-config=false --tlog-upload=false --key k img", b);
    }

    @Test
    void keepsAndBacksUpExistingCosign() throws Exception {
        DumbSlave agent = j.createSlave();
        File root = new File(agent.getRemoteFS());
        File oldBin = new File(root, "tools/cosign/v3.1.7/cosign");
        File oldWrapper = new File(root, "tools/cosign/bin/cosign");
        oldBin.getParentFile().mkdirs();
        oldWrapper.getParentFile().mkdirs();
        Files.writeString(oldBin.toPath(), "old-binary");
        Files.writeString(oldWrapper.toPath(), "#!/bin/sh\necho old-wrapper\n");

        j.waitOnline(agent);

        assertEquals("old-binary", Files.readString(oldBin.toPath()), "other versions are never touched");
        File[] baks = oldWrapper.getParentFile().listFiles((d, n) -> n.startsWith("cosign.bak-"));
        assertNotNull(baks);
        assertEquals(1, baks.length);
        assertTrue(Files.readString(baks[0].toPath()).contains("old-wrapper"));
        assertTrue(Files.readString(oldWrapper.toPath()).contains(Wrapper.MARKER));

        // Reconnecting an up-to-date agent changes nothing.
        agent.toComputer().disconnect(null).get();
        j.waitOnline(agent);
        assertEquals(1, oldWrapper.getParentFile().listFiles((d, n) -> n.startsWith("cosign.bak-")).length);
    }

    @Test
    void badChecksumKeepsPreviousCosignAndAgentOnline() throws Exception {
        CosignGlobalConfiguration.get().setChecksums("0".repeat(64) + "  " + asset + "\n");
        DumbSlave agent = j.createSlave();
        File oldWrapper = new File(agent.getRemoteFS(), "tools/cosign/bin/cosign");
        oldWrapper.getParentFile().mkdirs();
        Files.writeString(oldWrapper.toPath(), "#!/bin/sh\necho old-wrapper\n");

        j.waitOnline(agent);

        assertTrue(agent.toComputer().isOnline());
        assertEquals("#!/bin/sh\necho old-wrapper\n", Files.readString(oldWrapper.toPath()));
        assertFalse(base(agent).child("v9.9.9/cosign").exists());
    }

    @Test
    void disabledInstallsNothing() throws Exception {
        CosignGlobalConfiguration.get().setEnabled(false);
        DumbSlave agent = j.createOnlineSlave();
        assertFalse(base(agent).exists());
        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("node('" + agent.getNodeName() + "') { sh 'echo PATH=$PATH' }", true));
        WorkflowRun b = j.assertBuildStatus(Result.SUCCESS, p.scheduleBuild2(0));
        j.assertLogNotContains("tools/cosign/bin", b);
    }
}
