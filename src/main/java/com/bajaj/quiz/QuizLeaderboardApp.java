package com.bajaj.quiz;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class QuizLeaderboardApp {

    private static final String BASE_URL = "https://devapigw.vidalhealthtpa.com/srm-quiz-task";
    private static final int TOTAL_POLLS = 10;
    private static final long POLL_DELAY_MILLIS = 5_000L;
    private static final int MAX_POLL_RETRIES = 25;
    private static final long RETRY_BACKOFF_MILLIS = 2_000L;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private QuizLeaderboardApp() {
    }

    public static void main(String[] args) {
        String regNo = resolveRegNo(args);
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();

        try {
            LeaderboardResult result = pollAndBuildLeaderboard(httpClient, regNo);
            SubmitResponse submitResponse = submitLeaderboard(httpClient, regNo, result.leaderboard());
            printExecutionSummary(regNo, result, submitResponse);
        } catch (Exception ex) {
            System.err.println("Execution failed: " + ex.getMessage());
            ex.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static String resolveRegNo(String[] args) {
        if (args != null && args.length > 0 && args[0] != null && !args[0].isBlank()) {
            return args[0].trim();
        }

        String envRegNo = System.getenv("REG_NO");
        if (envRegNo != null && !envRegNo.isBlank()) {
            return envRegNo.trim();
        }

        throw new IllegalArgumentException("Registration number missing. Pass as first argument or REG_NO env variable.");
    }

    private static LeaderboardResult pollAndBuildLeaderboard(HttpClient httpClient, String regNo)
            throws IOException, InterruptedException {

        Set<String> uniqueRoundParticipant = new HashSet<>();
        Map<String, Integer> participantTotals = new HashMap<>();
        int totalEventsSeen = 0;
        int duplicateEvents = 0;
        String expectedSetId = null;

        for (int poll = 0; poll < TOTAL_POLLS; poll++) {
            String responseBody = fetchPollResponse(httpClient, regNo, poll);
            PollResponse pollResponse = parsePollResponse(responseBody);
            validatePollResponse(pollResponse, regNo, poll);
            expectedSetId = validateSetId(expectedSetId, pollResponse.setId(), poll);
            List<Event> events = pollResponse.events() == null ? List.of() : pollResponse.events();

            totalEventsSeen += events.size();

            for (Event event : events) {
                validateEvent(event, poll);
                String dedupeKey = event.roundId() + "::" + event.participant();
                if (!uniqueRoundParticipant.add(dedupeKey)) {
                    duplicateEvents++;
                    continue;
                }

                participantTotals.merge(event.participant(), event.score(), Integer::sum);
            }

            if (poll < TOTAL_POLLS - 1) {
                Thread.sleep(POLL_DELAY_MILLIS);
            }
        }

        List<LeaderboardEntry> leaderboard = participantTotals.entrySet().stream()
                .map(entry -> new LeaderboardEntry(entry.getKey(), entry.getValue()))
                .sorted(Comparator.comparingInt(LeaderboardEntry::totalScore).reversed()
                        .thenComparing(LeaderboardEntry::participant))
                .toList();

        int combinedTotal = leaderboard.stream().mapToInt(LeaderboardEntry::totalScore).sum();
        return new LeaderboardResult(leaderboard, totalEventsSeen, duplicateEvents, combinedTotal);
    }

    private static String fetchPollResponse(HttpClient httpClient, String regNo, int poll)
            throws IOException, InterruptedException {
        String encodedRegNo = URLEncoder.encode(regNo, StandardCharsets.UTF_8);
        String url = BASE_URL + "/quiz/messages?regNo=" + encodedRegNo + "&poll=" + poll;

        IOException lastException = null;

        for (int attempt = 1; attempt <= MAX_POLL_RETRIES; attempt++) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "application/json")
                    .GET()
                    .timeout(Duration.ofSeconds(30))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return response.body();
            }

            lastException = new IOException("Poll request failed for poll=" + poll
                    + ", attempt=" + attempt
                    + ", status=" + response.statusCode()
                    + ", body=" + response.body());

            boolean retriable = response.statusCode() >= 500;
            if (!retriable || attempt == MAX_POLL_RETRIES) {
                throw lastException;
            }

            Thread.sleep(RETRY_BACKOFF_MILLIS);
        }

        throw lastException;
    }

    private static SubmitResponse submitLeaderboard(HttpClient httpClient, String regNo, List<LeaderboardEntry> leaderboard)
            throws IOException, InterruptedException {
        String payload = buildSubmitPayload(regNo, leaderboard);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/quiz/submit"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .timeout(Duration.ofSeconds(30))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Submit request failed with status=" + response.statusCode() + ", body=" + response.body());
        }

        SubmitResponse submitResponse = parseSubmitResponse(response.body());
        if (submitResponse.submittedTotal() != null
                && submitResponse.expectedTotal() != null
                && !submitResponse.submittedTotal().equals(submitResponse.expectedTotal())) {
            throw new IOException("Submission total mismatch. submittedTotal=" + submitResponse.submittedTotal()
                    + ", expectedTotal=" + submitResponse.expectedTotal());
        }
        return submitResponse;
    }

    private static PollResponse parsePollResponse(String json) throws JsonProcessingException {
        return OBJECT_MAPPER.readValue(json, PollResponse.class);
    }

    private static void validatePollResponse(PollResponse response, String expectedRegNo, int expectedPoll) {
        if (response == null) {
            throw new IllegalArgumentException("Poll response is null for poll=" + expectedPoll);
        }
        if (!expectedRegNo.equals(response.regNo())) {
            throw new IllegalArgumentException("Unexpected regNo in poll response for poll=" + expectedPoll
                    + ". expected=" + expectedRegNo + ", actual=" + response.regNo());
        }
        if (response.pollIndex() != expectedPoll) {
            throw new IllegalArgumentException("Unexpected pollIndex in response. expected=" + expectedPoll
                    + ", actual=" + response.pollIndex());
        }
    }

    private static String validateSetId(String expectedSetId, String currentSetId, int poll) {
        // setId is treated as optional metadata; core scoring logic does not depend on it.
        if (currentSetId == null || currentSetId.isBlank()) {
            return expectedSetId;
        }
        if (expectedSetId == null) {
            return currentSetId;
        }
        if (!expectedSetId.equals(currentSetId)) {
            throw new IllegalArgumentException("setId changed across polls. expected=" + expectedSetId
                    + ", actual=" + currentSetId + ", poll=" + poll);
        }
        return expectedSetId;
    }

    private static void validateEvent(Event event, int poll) {
        if (event == null) {
            throw new IllegalArgumentException("Null event in poll=" + poll);
        }
        if (event.roundId() == null || event.roundId().isBlank()) {
            throw new IllegalArgumentException("Missing roundId in poll=" + poll);
        }
        if (event.participant() == null || event.participant().isBlank()) {
            throw new IllegalArgumentException("Missing participant in poll=" + poll);
        }
    }

    private static String buildSubmitPayload(String regNo, List<LeaderboardEntry> leaderboard) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"regNo\":\"").append(escapeJson(regNo)).append("\",\"leaderboard\":[");
        for (int i = 0; i < leaderboard.size(); i++) {
            LeaderboardEntry entry = leaderboard.get(i);
            sb.append("{\"participant\":\"").append(escapeJson(entry.participant()))
                    .append("\",\"totalScore\":").append(entry.totalScore()).append("}");
            if (i < leaderboard.size() - 1) {
                sb.append(',');
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    private static SubmitResponse parseSubmitResponse(String json) throws JsonProcessingException {
        return OBJECT_MAPPER.readValue(json, SubmitResponse.class);
    }

    private static String escapeJson(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void printExecutionSummary(String regNo, LeaderboardResult result, SubmitResponse submitResponse) {
        System.out.println("Registration Number: " + regNo);
        System.out.println("Polls executed: " + TOTAL_POLLS);
        System.out.println("Events seen: " + result.totalEventsSeen());
        System.out.println("Duplicate events ignored: " + result.duplicateEvents());
        System.out.println("Combined total score: " + result.combinedTotalScore());
        System.out.println("Leaderboard:");
        for (int i = 0; i < result.leaderboard().size(); i++) {
            LeaderboardEntry entry = result.leaderboard().get(i);
            System.out.printf("%d. %s -> %d%n", i + 1, entry.participant(), entry.totalScore());
        }
        System.out.println();
        System.out.println("Submit API response:");
        System.out.println("isCorrect: " + submitResponse.isCorrect());
        System.out.println("isIdempotent: " + submitResponse.isIdempotent());
        System.out.println("submittedTotal: " + submitResponse.submittedTotal());
        System.out.println("expectedTotal: " + submitResponse.expectedTotal());
        System.out.println("totalPollsMade: " + submitResponse.totalPollsMade());
        System.out.println("attemptCount: " + submitResponse.attemptCount());
        System.out.println("message: " + submitResponse.message());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PollResponse(String regNo, String setId, int pollIndex, List<Event> events) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Event(String roundId, String participant, int score) {
    }

    private record LeaderboardEntry(String participant, int totalScore) {
    }

    private record LeaderboardResult(
            List<LeaderboardEntry> leaderboard,
            int totalEventsSeen,
            int duplicateEvents,
            int combinedTotalScore) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SubmitResponse(
            Boolean isCorrect,
            Boolean isIdempotent,
            Integer submittedTotal,
            Integer expectedTotal,
            Integer totalPollsMade,
            Integer attemptCount,
            String message) {
    }
}
