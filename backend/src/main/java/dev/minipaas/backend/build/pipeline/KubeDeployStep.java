package dev.minipaas.backend.build.pipeline;

import java.time.Duration;

import io.fabric8.kubernetes.client.KubernetesClientException;

import org.springframework.stereotype.Component;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.k8s.DeploymentFailedException;
import dev.minipaas.backend.k8s.KubeDeployer;
import dev.minipaas.backend.k8s.RouteCheck;

/** Last step: run the pushed image on k3s and wait until it serves {@code http://<app>.<domain>}. */
@Component
public class KubeDeployStep implements PipelineStep {

    /** How long to wait for Traefik to route a freshly ready app; it usually takes about a second. */
    static final Duration ROUTE_WAIT = Duration.ofSeconds(20);

    private final KubeDeployer deployer;
    private final RouteCheck routes;
    private final MinipaasProperties props;

    public KubeDeployStep(KubeDeployer deployer, RouteCheck routes, MinipaasProperties props) {
        this.deployer = deployer;
        this.routes = routes;
        this.props = props;
    }

    @Override
    public BuildStep step() {
        return BuildStep.DEPLOY;
    }

    @Override
    public void execute(BuildContext ctx) throws StepFailedException, InterruptedException {
        if (ctx.image() == null) {
            throw new StepFailedException(step(), "no image to deploy");
        }
        try {
            deployer.deploy(ctx.appName(), ctx.image(), ctx.port(), ctx.buildId(), ctx::info);
        } catch (DeploymentFailedException e) {
            throw new StepFailedException(step(), e.getMessage(), e);
        } catch (KubernetesClientException e) {
            throw new StepFailedException(step(), "Kubernetes API error: " + apiMessage(e)
                    + " (is k3s running? systemctl status k3s; kubectl get nodes)", e);
        }
        String url = props.appUrl(ctx.appName());
        if (routes.waitUntilRouted(url, ROUTE_WAIT, Duration.ofMillis(250))) {
            ctx.info("Live at " + url);
        } else {
            // the pod is ready, so the deploy counts; only the route is missing
            ctx.info("Deployed, but " + url + " is not routed by Traefik after " + ROUTE_WAIT.toSeconds()
                    + " s (check: kubectl -n kube-system get pods | grep traefik)");
        }
    }

    private static String apiMessage(KubernetesClientException e) {
        if (e.getStatus() != null && e.getStatus().getMessage() != null) {
            return e.getStatus().getMessage();
        }
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root == e ? String.valueOf(e.getMessage()) : e.getMessage() + ": " + root;
    }
}
