package com.devpilot.backend.service.indexing;

import com.devpilot.backend.Entity.IndexStatus;
import com.devpilot.backend.Entity.Repository;
import com.devpilot.backend.exception.BadRequestException;
import com.devpilot.backend.exception.NotFoundException;
import com.devpilot.backend.reposistory.RepositoryRepository;
import com.devpilot.backend.service.UserService;
import com.devpilot.backend.service.ai.RagSettings;
import com.devpilot.backend.service.github.GitHubRateLimiter;
import com.devpilot.backend.service.github.GithubApiClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Slf4j
public class IndexingService {
    private static final int VECTOR_BATCH_SIZE = 32;
    private static final int PROGRESS_EVERY_N_FILES = 5;
    private final VectorStore vectorStore;
    private final RepositoryRepository repositoryRepository;
    
    private final UserService userService;
    private final GithubApiClient gitHubApiClient;
    private final CodeFileFilter fileFilter;
    private final CodeChunker codeChunker;
    private final GitHubRateLimiter rateLimiter;
    private final Executor indexingExecutor;
    private final ConcurrentHashMap<UUID, FutureTask<Void>> activeJobs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AtomicBoolean> cancellationRequests = new ConcurrentHashMap<>();

    
    
    @Value("${app.indexing.max-file-bytes}")
    private long maxFileByte;

    public IndexingService(
            VectorStore vectorStore,
            RepositoryRepository repositoryRepository,
            UserService userService,
            GithubApiClient gitHubApiClient,
            CodeFileFilter fileFilter,
            CodeChunker codeChunker,
            GitHubRateLimiter rateLimiter,
            @Qualifier("indexingExecutor") Executor indexingExecutor) {
        this.vectorStore = vectorStore;
        this.repositoryRepository = repositoryRepository;
        this.userService = userService;
        this.gitHubApiClient = gitHubApiClient;
        this.fileFilter = fileFilter;
        this.codeChunker = codeChunker;
        this.rateLimiter = rateLimiter;
        this.indexingExecutor = indexingExecutor;
    }
    
    public Repository startIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId).
                orElseThrow(() -> new NotFoundException("Repository does not exist"));
        
        if(repo.getIndexStatus() == IndexStatus.INDEXING){
            throw new BadRequestException("Repository already being indexed");
        }
        
        repo.setIndexStatus(IndexStatus.INDEXING);
        repo.setFilesProcessed(0);
        repo.setFilesTotal(0);
        repo.setChunkCount(0);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());
        return repositoryRepository.save(repo);
        
    }
    
    public void indexAsync(UUID repoId, UUID userId) {
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        AtomicBoolean started = new AtomicBoolean();
        cancellationRequests.put(repoId, cancellationRequested);
        FutureTask<Void> task = new FutureTask<>(() -> {
            started.set(true);
            try {
                doIndex(repoId, userId);
            } catch (Exception ex) {
                if (isCancellationRequested(repoId)) {
                    markCancelled(repoId);
                } else {
                    log.error("Indexing failed for repository {}", repoId, ex);
                    markFailed(repoId, ex.getMessage());
                }
            } finally {
                cancellationRequests.remove(repoId, cancellationRequested);
            }
            return null;
        }) {
            @Override
            protected void done() {
                activeJobs.remove(repoId, this);
                if (!started.get()) {
                    cancellationRequests.remove(repoId, cancellationRequested);
                }
            }
        };

        activeJobs.put(repoId, task);
        try {
            indexingExecutor.execute(task);
        } catch (RuntimeException ex) {
            activeJobs.remove(repoId, task);
            markFailed(repoId, ex.getMessage());
            throw ex;
        }
    }

    public Repository cancelIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository does not exist"));
        if (repo.getIndexStatus() != IndexStatus.INDEXING) {
            throw new BadRequestException("Repository is not being indexed");
        }

        FutureTask<Void> task = activeJobs.get(repoId);
        AtomicBoolean cancellationRequested = cancellationRequests.get(repoId);
        if (cancellationRequested != null) {
            cancellationRequested.set(true);
        }
        if (task != null) {
            task.cancel(true);
        }
        markCancelled(repoId);
        return repositoryRepository.findById(repoId).orElse(repo);
    }

    /** A process restart interrupts in-memory jobs, so clear persisted stale INDEXING states. */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void markInterruptedJobsAfterRestart() {
        for (Repository repo : repositoryRepository.findByIndexStatus(IndexStatus.INDEXING)) {
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage("Indexing was interrupted when the server stopped. Retry indexing.");
            repo.setUpdatedAt(Instant.now());
        }
    }
    
    private void doIndex(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));
        String token = userService.decryptAccessToken(userService.requiredById(userId));
        
        deleteExistingVectors(repoId.toString());
        checkCancellation(repoId);
        
        Map<String, Object> tree = gitHubApiClient.getRepoTree(
                token, repo.getOwner(), repo.getName(), repo.getDefaultBranch());
        checkCancellation(repoId);
        List<String> filePaths = listIndexableFiles(tree);
        
        updateProgress(repoId, filePaths.size(), 0, 0, IndexStatus.INDEXING, null);
        
        List<Document> batch = new ArrayList<>();
        int processed = 0;
        int totalChunks = 0;
        
        for (String path : filePaths) {
            checkCancellation(repoId);
            try {
                String content = gitHubApiClient.getFileContent(
                        token, repo.getOwner(), repo.getName(), path);
                checkCancellation(repoId);
                List<Document> chunks = codeChunker.chunkFile(repoId.toString(), path, content);
                batch.addAll(chunks);
                totalChunks += chunks.size();
                if (batch.size() >= VECTOR_BATCH_SIZE) {
                    checkCancellation(repoId);
                    vectorStore.add(batch);
                    batch.clear();
                }
            } catch (Exception ex) {
                if (isCancellationRequested(repoId)) {
                    throw new CancellationException("Indexing cancelled");
                }
                log.warn("Skipping file {} in {}: {}", path, repo.getFullName(), ex.getMessage());
            }
            
            processed++;
            if (processed % PROGRESS_EVERY_N_FILES == 0 || processed == filePaths.size()) {
                updateProgress(repoId, filePaths.size(), processed, totalChunks, IndexStatus.INDEXING, null);
            }
            rateLimiter.pause();
        }
        
        if (!batch.isEmpty()) {
            checkCancellation(repoId);
            vectorStore.add(batch);
        }
        
        checkCancellation(repoId);
        markReady(repoId, filePaths.size(), processed, totalChunks, repo.getFullName());
    }
    
    
    @SuppressWarnings("unchecked")
    private List<String> listIndexableFiles(Map<String, Object> tree) {
        if (tree == null || tree.get("tree") == null) {
            return List.of();
        }
        
        List<Map<String, Object>> entries = (List<Map<String, Object>>) tree.get("tree");
        return entries.stream()
                .filter(entry -> "blob".equals(String.valueOf(entry.get("type"))))
                .filter(entry -> {
                    String path = String.valueOf(entry.get("path"));
                    long size = entry.get("size") instanceof Number n ? n.longValue() : 0L;
                    return fileFilter.isEligible(path, size, maxFileByte);
                })
                .map(entry -> String.valueOf(entry.get("path")))
                .toList();
    }
    
    private void deleteExistingVectors(String repoId) {
        try {
            var filter = new FilterExpressionBuilder().eq(RagSettings.METADATA_REPO_ID, repoId).build();
            vectorStore.delete(filter);
        } catch (Exception ex) {
            log.warn("Could not delete existing vectors for repo {}: {}", repoId, ex.getMessage());
        }
    };

    private boolean isCancellationRequested(UUID repoId) {
        FutureTask<Void> task = activeJobs.get(repoId);
        AtomicBoolean cancellationRequested = cancellationRequests.get(repoId);
        return Thread.currentThread().isInterrupted()
                || (task != null && task.isCancelled())
                || (cancellationRequested != null && cancellationRequested.get());
    }

    private void checkCancellation(UUID repoId) {
        if (isCancellationRequested(repoId)) {
            throw new CancellationException("Indexing cancelled");
        }
    }
    
    @Transactional
    protected void updateProgress(
            UUID repoId,
            int total,
            int processed,
            int chunks,
            IndexStatus status,
            String error) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            if (repo.getIndexStatus() == IndexStatus.CANCELLED) return;
            repo.setFilesTotal(total);
            repo.setFilesProcessed(processed);
            repo.setChunkCount(chunks);
            repo.setIndexStatus(status);
            repo.setErrorMessage(error);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }
    
    @Transactional
    protected void markReady(UUID repoId, int totalFiles, int processedFiles, int totalChunks, String fullName) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            if (repo.getIndexStatus() != IndexStatus.INDEXING) return;
            repo.setIndexStatus(IndexStatus.READY);
            repo.setFilesTotal(totalFiles);
            repo.setFilesProcessed(processedFiles);
            repo.setChunkCount(totalChunks);
            repo.setIndexedAt(Instant.now());
            repo.setErrorMessage(null);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
        log.info("Indexed {} files ({} chunks) for {}", processedFiles, totalChunks, fullName);
    }
    
    @Transactional
    protected void markFailed(UUID repoId, String message) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            if (repo.getIndexStatus() == IndexStatus.CANCELLED) return;
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage(message != null && message.length() > 2000
                    ? message.substring(0, 2000)
                    : message);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

    @Transactional
    protected void markCancelled(UUID repoId) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.CANCELLED);
            repo.setErrorMessage("Indexing was cancelled.");
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }
    
    
}
