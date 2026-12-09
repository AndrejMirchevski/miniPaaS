package dev.minipaas.backend.build;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import dev.minipaas.backend.app.App;

public interface BuildRepository extends JpaRepository<Build, Long> {

    List<Build> findByAppOrderByIdDesc(App app);

    /**
     * Reads a build and locks its row until the transaction ends ({@code SELECT … FOR UPDATE}):
     * the worker starting a build and a cancel request can't both act on the same QUEUED build.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from Build b where b.id = :id")
    Optional<Build> findByIdForUpdate(Long id);

    @Query("select b.id from Build b where b.app = :app order by b.id")
    List<Long> findIdsByApp(App app);

    Optional<Build> findFirstByAppOrderByIdDesc(App app);

    Optional<Build> findFirstByAppAndStatusOrderByIdAsc(App app, BuildStatus status);

    boolean existsByAppAndStatusIn(App app, Collection<BuildStatus> statuses);

    List<Build> findByStatusOrderByIdAsc(BuildStatus status);

    void deleteByApp(App app);
}
