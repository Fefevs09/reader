package dev.reader;

interface ChallengeDelivery {
	void send(String email, String purpose, String token);
}
