Feature: Transfer lifecycle
  A maker submits payment instructions; large ones wait for a different checker; the orchestrator then
  drives accepted transfers to completion. Every submission is idempotent.

  Background:
    Given a maker, a checker and an ops user with valid UAM tokens

  Scenario: A small transfer is accepted immediately and completes
    When the maker submits a transfer of 250000 minor units
    Then the response status is 202 and the transfer status is "ACCEPTED"
    And exactly 1 TransferAccepted event is queued for it
    When the orchestrator reports the statuses "FUNDS_HELD, SCREENED, CAPTURED, CREDITED, COMPLETED"
    Then the maker sees the transfer as "COMPLETED"

  Scenario: A large transfer waits for a checker and then proceeds
    When the maker submits a transfer of 10000000 minor units
    Then the response status is 202 and the transfer status is "PENDING_APPROVAL"
    And exactly 0 TransferAccepted event is queued for it
    When the checker approves the transfer
    Then the transfer status is "ACCEPTED"
    And exactly 1 TransferAccepted event is queued for it

  Scenario: The maker cannot approve their own transfer
    When the maker submits a transfer of 10000000 minor units
    And the maker tries to approve the transfer using a token that also has the CHECKER role
    Then the response status is 403 with error code "MAKER_CHECKER_VIOLATION"
    And the transfer status is "PENDING_APPROVAL"

  Scenario: A checker rejects a transfer
    When the maker submits a transfer of 20000000 minor units
    And the checker rejects the transfer with reason "beneficiary not verified"
    Then the transfer status is "REJECTED"
    And exactly 0 TransferAccepted event is queued for it

  Scenario: A fraud hold parks the transfer and it resumes after release
    When the maker submits a transfer of 900000 minor units
    And the orchestrator reports the statuses "FUNDS_HELD, FRAUD_HOLD"
    Then the transfer status is "FRAUD_HOLD"
    When the orchestrator reports the statuses "SCREENED, CAPTURED, CREDITED, COMPLETED"
    Then the transfer status is "COMPLETED"

  Scenario: A failed transfer ends FAILED with the reason
    When the maker submits a transfer of 100000 minor units
    And the orchestrator reports the statuses "FUNDS_HELD"
    And the orchestrator reports failure "INSUFFICIENT_FUNDS"
    Then the transfer status is "FAILED"

  Scenario: Retrying with the same idempotency key does not create a second transfer
    When the maker submits a transfer of 300000 minor units with key "11111111-2222-4333-8444-555555555555"
    And the maker submits the same transfer again with the same key
    Then the second response is a replay of the first
    And only 1 transfer exists for that endToEndId

  Scenario: Reusing an idempotency key for a different payment is refused
    When the maker submits a transfer of 300000 minor units
    And the maker submits a transfer of 300001 minor units with the same key
    Then the response status is 422 with error code "IDEMPOTENCY_KEY_REUSED"

  Scenario: Another maker cannot see the transfer
    When the maker submits a transfer of 100000 minor units
    Then a different maker asking for the transfer gets 404
    And the checker can read the transfer
