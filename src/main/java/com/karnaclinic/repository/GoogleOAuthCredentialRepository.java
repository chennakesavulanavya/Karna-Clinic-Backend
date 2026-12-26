package com.karnaclinic.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import com.karnaclinic.entity.GoogleOAuthCredential;

/**
 * Spring Data JPA repository accessing the clinic's encrypted Google OAuth credential row.
 */
public interface GoogleOAuthCredentialRepository extends JpaRepository<GoogleOAuthCredential, Long> {
}
