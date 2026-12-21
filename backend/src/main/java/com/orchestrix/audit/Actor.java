package com.orchestrix.audit;

/** Who caused a change: a signed-in user, a worker process, or the system (e.g. lease recovery). */
public record Actor(Type type, Long userId, String label) {

    public enum Type { USER, WORKER, SYSTEM }

    public static Actor user(Long userId) {
        return new Actor(Type.USER, userId, null);
    }

    public static Actor worker(String workerId) {
        return new Actor(Type.WORKER, null, workerId);
    }

    public static Actor system(String component) {
        return new Actor(Type.SYSTEM, null, component);
    }
}
