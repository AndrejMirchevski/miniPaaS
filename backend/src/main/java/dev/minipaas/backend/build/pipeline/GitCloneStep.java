package dev.minipaas.backend.build.pipeline;

import java.io.IOException;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.EmptyProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevCommit;
import org.springframework.stereotype.Component;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.config.MinipaasProperties;

/** Shallow-clones the app's repository with JGit, then locates the app folder. */
@Component
public class GitCloneStep implements PipelineStep {

    private final SourceLocator locator;
    private final MinipaasProperties props;

    public GitCloneStep(SourceLocator locator, MinipaasProperties props) {
        this.locator = locator;
        this.props = props;
    }

    @Override
    public BuildStep step() {
        return BuildStep.CLONE;
    }

    @Override
    public void execute(BuildContext ctx) throws StepFailedException, InterruptedException {
        ctx.info("Cloning " + ctx.gitUrl() + " (depth 1)");
        try (Git git = Git.cloneRepository()
                .setURI(ctx.gitUrl())
                .setDirectory(ctx.cloneDir().toFile())
                .setDepth(1)
                .setNoTags()
                .setTimeout((int) Math.min(Integer.MAX_VALUE, props.buildTimeout().toSeconds()))
                .setProgressMonitor(new CancelOnInterrupt())
                .call()) {
            ObjectId head = git.getRepository().resolve(Constants.HEAD);
            if (head == null) {
                throw new StepFailedException(step(), "the repository has no commits");
            }
            RevCommit commit = git.getRepository().parseCommit(head);
            ctx.setCommitSha(head.name());
            ctx.info("Cloned commit " + head.abbreviate(7).name() + ": " + commit.getShortMessage());
        } catch (GitAPIException | JGitInternalException e) {
            if (Thread.interrupted()) {
                throw new InterruptedException("clone cancelled");
            }
            throw new StepFailedException(step(), "git clone failed: " + rootMessage(e), e);
        } catch (IOException e) {
            throw new StepFailedException(step(), "cannot read the cloned repository: " + e.getMessage(), e);
        }
        locator.locate(ctx);
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t == e ? e.getMessage() : e.getMessage() + " (" + t.getMessage() + ")";
    }

    /** JGit polls isCancelled() during transfers: lets a thread interrupt abort the clone. */
    private static final class CancelOnInterrupt extends EmptyProgressMonitor {
        @Override
        public boolean isCancelled() {
            return Thread.currentThread().isInterrupted();
        }
    }
}
