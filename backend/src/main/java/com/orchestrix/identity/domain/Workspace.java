package com.orchestrix.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "workspaces")
public class Workspace {

    @Id
    private Long id;

    @Column(nullable = false)
    private String name;

    protected Workspace() {
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }
}
