package com.devpilot.backend.reposistory;

import com.devpilot.backend.Entity.Repository;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.devpilot.backend.Entity.IndexStatus;

public interface RepositoryRepository extends JpaRepository<Repository, UUID> {
    List<Repository> findByUserIdOrderByFullNameAsc(UUID userId);
    
    Optional<Repository> findByIdAndUserId(UUID id, UUID userId);
    
    Optional<Repository> findByUserIdAndGithubRepoId(UUID userId,Long githubRepoId);

    List<Repository> findByIndexStatus(IndexStatus indexStatus);
}
