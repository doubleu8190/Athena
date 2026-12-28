ALTER TABLE thread_branches
    RENAME COLUMN base_checkpoint_id TO fork_checkpoint_id;

ALTER TABLE graph_runs
    RENAME COLUMN base_checkpoint_id TO start_checkpoint_id;
