# MiniPaaS live demo (after the slides)

1. **Dashboard:** show `hello` as RUNNING and click its link.
2. **New app:** name `demo`, Git URL `file:///home/andrej/minipaas`, subfolder `demo-app`, then Create.
3. **Watch the build:** the log streams live through CLONE → WARM → BUILD → PUSH → DEPLOY. Then click "Live at…".
4. **Under the hood:** run `kubectl -n minipaas get pods,svc,ingress` in a terminal.
5. **Change the code:** edit the message, `git commit -am "v2"`, click Deploy. The new version goes live with no downtime.
6. **Self-healing:** delete the pod with `kubectl -n minipaas delete pod -l minipaas.dev/app=demo`. It comes back by itself.
7. **Offline (optional):** unplug the network, deploy again, and it still works.
8. **Close:** "From Git to a live URL in about 15 seconds, on one machine, with no internet."
