package dev.minipaas.backend.build;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import dev.minipaas.backend.app.App;

public interface BuildRepository extends JpaRepository<Build, Long> {

    List<Build> findByAppOrderByIdDesc(App app);

    Optional<Build> findFirstByAppOrderByIdDesc(App app);

    Optional<Build> findFirstByAppAndStatusOrderByIdAsc(App app, BuildStatus status);

    boolean existsByAppAndStatusIn(App app, Collection<BuildStatus> statuses);

    List<Build> findByStatusOrderByIdAsc(BuildStatus status);

    void deleteByApp(App app);
}
