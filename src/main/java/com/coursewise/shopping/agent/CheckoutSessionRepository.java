package com.coursewise.shopping.agent;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CheckoutSessionRepository extends JpaRepository<CheckoutSessionEntity, String> {}
