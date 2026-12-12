package com.coursewise.shopping.agent;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CartSessionRepository extends JpaRepository<CartSessionEntity, String> {}
