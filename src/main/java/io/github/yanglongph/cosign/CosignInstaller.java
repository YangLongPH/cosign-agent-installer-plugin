package io.github.yanglongph.cosign;

import hudson.FilePath;
import hudson.ProxyConfiguration;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import hudson.util.LogTaskListener;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.MasterToSlaveFileCallable;
import jenkins.model.Jenkins;
import jenkins.security.MasterToSlaveCallable;

/**
 * Puts cosign on a node:
 * <pre>
 *   &lt;node root&gt;/&lt;installDir&gt;/&lt;version&gt;/cosign   real binary, sha256-verified, never overwritten in place
 *   &lt;node root&gt;/&lt;installDir&gt;/bin/cosign          wrapper (cosign.cmd on Windows), the directory put on PATH
 * </pre>
 * The binary is fetched once by the controller into {@code $JENKINS_HOME/cosign-agent-installer/<version>/}
 * and streamed to agents over the agent channel, so agents need no Internet access and no credentials.
 * Anything that would be replaced is first renamed to {@code *.bak-<timestamp>}; a new binary or wrapper
 * that fails {@code cosign version} is discarded and the previous one is kept.
 */
public final class CosignInstaller {

    private static final Logger LOGGER = Logger.getLogger(CosignInstaller.class.getName());

    private CosignInstaller() {}

    /** Install on every online node the configuration applies to, in the background. */
    public static void installOnAllAsync(String reason) {
        Jenkins j = Jenkins.getInstanceOrNull();
        if (j == null) {
            return;
        }
        for (Computer c : j.getComputers()) {
            Node node = c.getNode();
            VirtualChannel ch = c.getChannel();
            if (node == null || ch == null || c.isOffline()) {
                continue;
            }
            Computer.threadPoolForRemoting.submit(() -> {
                TaskListener l = new LogTaskListener(LOGGER, Level.INFO);
                try {
                    FilePath root = node.getRootPath();
                    if (root != null) {
                        install(node, root, ch, l);
                    }
                } catch (Exception e) {
                    LOGGER.log(
                            Level.WARNING,
                            "cosign install on " + node.getDisplayName() + " (" + reason + ") failed",
                            e);
                }
            });
        }
    }

    /** Idempotent: does nothing (beyond two checksum reads) when the node is already up to date. */
    public static void install(Node node, FilePath root, VirtualChannel ch, TaskListener listener)
            throws IOException, InterruptedException {
        CosignGlobalConfiguration cfg = CosignGlobalConfiguration.get();
        if (cfg == null || !cfg.appliesTo(node)) {
            return;
        }
        String log = "[cosign-agent-installer] " + node.getDisplayName() + ": ";
        Platform p = ch.call(new DetectPlatform());
        if (p.asset == null) {
            listener.getLogger().println(log + "unsupported platform " + p.os + "/" + p.arch + ", skipped");
            return;
        }
        String sha = cfg.checksumFor(p.asset);
        if (sha == null) {
            listener.getLogger().println(log + "no sha256 configured for " + p.asset + ", skipped");
            return;
        }

        FilePath base = root.child(cfg.getInstallDir());
        FilePath verDir = base.child(cfg.getVersion());
        FilePath real = verDir.child(p.windows ? "cosign.exe" : "cosign");

        if (!sha.equals(real.act(new Sha256()))) {
            File cached = fetchToController(cfg, p.asset, sha, listener);
            verDir.mkdirs();
            FilePath tmp = verDir.child(real.getName() + ".tmp");
            tmp.copyFrom(new FilePath(cached));
            if (!sha.equals(tmp.act(new Sha256()))) {
                tmp.delete();
                throw new IOException("sha256 mismatch after copying " + p.asset + " to " + node.getDisplayName());
            }
            if (!p.windows) {
                tmp.chmod(0755);
            }
            String out = tmp.act(new RunVersion());
            if (out == null) {
                tmp.delete();
                throw new IOException(p.asset + " does not run on " + node.getDisplayName() + "; previous cosign kept");
            }
            backup(real, listener, log);
            tmp.renameTo(real);
            listener.getLogger().println(log + "installed " + real.getRemote() + " (" + firstLine(out) + ")");
        }

        FilePath bin = base.child("bin");
        bin.mkdirs();
        FilePath wrapper = bin.child(p.windows ? "cosign.cmd" : "cosign");
        String content = p.windows ? Wrapper.windows(cfg, real.getRemote()) : Wrapper.unix(cfg, real.getRemote());
        if (wrapper.exists() && content.equals(wrapper.readToString())) {
            return;
        }
        FilePath tmp = bin.child(wrapper.getName() + ".tmp");
        tmp.write(content, "UTF-8");
        if (!p.windows) {
            tmp.chmod(0755);
            if (tmp.act(new RunVersion()) == null) {
                tmp.delete();
                throw new IOException(
                        "new wrapper does not run on " + node.getDisplayName() + "; previous wrapper kept");
            }
        }
        FilePath bak = backup(wrapper, listener, log);
        tmp.renameTo(wrapper);
        listener.getLogger().println(log + "wrapper " + wrapper.getRemote() + (bak != null ? " updated" : " created"));
    }

    /** Rename {@code f} to {@code f.bak-<timestamp>} if it exists. */
    private static FilePath backup(FilePath f, TaskListener listener, String log)
            throws IOException, InterruptedException {
        FilePath dir = f.getParent();
        if (dir == null || !f.exists()) {
            return null;
        }
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        FilePath bak = dir.child(f.getName() + ".bak-" + ts);
        f.renameTo(bak);
        listener.getLogger().println(log + "backed up " + f.getRemote() + " -> " + bak.getName());
        return bak;
    }

    /** Download once into the controller cache; reuse while the checksum matches. Admins may drop the file there by hand. */
    static synchronized File fetchToController(
            CosignGlobalConfiguration cfg, String asset, String sha, TaskListener listener) throws IOException {
        File dir = new File(Jenkins.get().getRootDir(), "cosign-agent-installer/" + cfg.getVersion());
        File f = new File(dir, asset);
        if (f.isFile() && sha.equals(sha256(f))) {
            return f;
        }
        Files.createDirectories(dir.toPath());
        String url = cfg.urlFor(asset);
        listener.getLogger().println("[cosign-agent-installer] controller downloading " + url);
        URL u = new URL(url);
        URLConnection con = "file".equals(u.getProtocol()) ? u.openConnection() : ProxyConfiguration.open(u);
        con.setConnectTimeout(30_000);
        con.setReadTimeout(120_000);
        File tmp = new File(dir, asset + ".part");
        try (InputStream in = con.getInputStream()) {
            Files.copy(in, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        String got = sha256(tmp);
        if (!sha.equals(got)) {
            Files.deleteIfExists(tmp.toPath());
            throw new IOException("sha256 mismatch for " + url + ": expected " + sha + ", got " + got);
        }
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return f;
    }

    static String sha256(File f) throws IOException {
        try (InputStream in =
                new DigestInputStream(Files.newInputStream(f.toPath()), MessageDigest.getInstance("SHA-256"))) {
            in.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of()
                    .formatHex(((DigestInputStream) in).getMessageDigest().digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static String firstLine(String s) {
        for (String l : s.split("\\R")) {
            if (l.contains("GitVersion")) {
                return l.replaceAll("\\s+", " ").trim();
            }
        }
        return s.split("\\R", 2)[0].trim();
    }

    static final class Platform implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        final String os;
        final String arch;
        final boolean windows;
        final String asset;

        Platform(String os, String arch) {
            this.os = os;
            this.arch = arch;
            String o = os.toLowerCase(Locale.ROOT);
            String a = arch.toLowerCase(Locale.ROOT);
            String ga = a.equals("amd64") || a.equals("x86_64")
                    ? "amd64"
                    : a.equals("aarch64") || a.equals("arm64") ? "arm64" : null;
            this.windows = o.startsWith("windows");
            String go = windows ? "windows" : o.startsWith("linux") ? "linux" : o.startsWith("mac") ? "darwin" : null;
            this.asset = go == null || ga == null ? null : "cosign-" + go + "-" + ga + (windows ? ".exe" : "");
        }
    }

    static final class DetectPlatform extends MasterToSlaveCallable<Platform, RuntimeException> {
        private static final long serialVersionUID = 1L;

        @Override
        public Platform call() {
            return new Platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        }
    }

    static final class Sha256 extends MasterToSlaveFileCallable<String> {
        private static final long serialVersionUID = 1L;

        @Override
        public String invoke(File f, VirtualChannel channel) throws IOException {
            return f.isFile() ? sha256(f) : null;
        }
    }

    /** Runs {@code <file> version}; returns its output, or null if it fails. */
    static final class RunVersion extends MasterToSlaveFileCallable<String> {
        private static final long serialVersionUID = 1L;

        @Override
        public String invoke(File f, VirtualChannel channel) throws IOException, InterruptedException {
            Process proc = new ProcessBuilder(f.getAbsolutePath(), "version")
                    .redirectErrorStream(true)
                    .start();
            proc.getOutputStream().close();
            String out;
            try (InputStream in = proc.getInputStream()) {
                if (!proc.waitFor(60, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    return null;
                }
                out = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            return proc.exitValue() == 0 ? out : null;
        }
    }
}
