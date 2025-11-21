package io.github.dataconnector.connector.googleforms;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.forms.v1.Forms;
import com.google.api.services.forms.v1.FormsScopes;
import com.google.api.services.forms.v1.model.Answer;
import com.google.api.services.forms.v1.model.FileUploadAnswer;
import com.google.api.services.forms.v1.model.Form;
import com.google.api.services.forms.v1.model.FormResponse;
import com.google.api.services.forms.v1.model.Item;
import com.google.api.services.forms.v1.model.ListFormResponsesResponse;
import com.google.api.services.forms.v1.model.Question;
import com.google.api.services.forms.v1.model.TextAnswer;
import com.google.auth.http.HttpCredentialsAdapter;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.UserCredentials;

import io.github.dataconnector.spi.DataSource;
import io.github.dataconnector.spi.DataStreamSource;
import io.github.dataconnector.spi.model.ConnectorContext;
import io.github.dataconnector.spi.model.ConnectorMetadata;
import io.github.dataconnector.spi.model.ConnectorResult;
import io.github.dataconnector.spi.stream.StreamCancellable;
import io.github.dataconnector.spi.stream.StreamObserver;

public class GoogleFormsConnector implements DataSource, DataStreamSource {

    private static final Logger logger = LoggerFactory.getLogger(GoogleFormsConnector.class);
    private static final String APPLICATION_NAME = "Universal Data Connector";
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @Override
    public String getType() {
        return "google-forms";
    }

    @Override
    public ConnectorMetadata getMetadata() {
        return ConnectorMetadata.builder()
                .name("Google Forms Connector")
                .description("Retrieves form structure and responses. Maps Question IDs to Titles.")
                .version("0.0.1")
                .author("Hai Pham Ngoc <ngochai285nd@gmail.com>")
                .build();
    }

    @Override
    public List<String> validateConfiguration(ConnectorContext context) {
        List<String> errors = new ArrayList<>();
        Map<String, Object> config = context.getConfiguration();

        if (config == null) {
            errors.add("Configuration is missing");
            return errors;
        }

        if (!config.containsKey("form_id")) {
            errors.add("Missing required configuration: form_id");
        }

        boolean hasServiceAccount = config.containsKey("credential_path") || config.containsKey("credential_json");
        boolean hasAccessToken = config.containsKey("access_token");

        if (!hasServiceAccount && !hasAccessToken) {
            errors.add("Missing authentication credentials. Use either service account or access token.");
        }

        return errors;
    }

    @Override
    public StreamCancellable startStream(ConnectorContext context, StreamObserver observer) throws Exception {
        AtomicBoolean running = new AtomicBoolean(true);
        String formId = context.getConfiguration("form_id", String.class).orElseThrow();
        int limit = context.getConfiguration("limit", Integer.class).orElse(-1);

        executor.submit(() -> {
            try {
                Forms service = createFormsService(context);

                Map<String, String> questionMapping = getQuestionMapping(service, formId);
                String pageToken = null;
                int totalProcessed = 0;

                do {
                    if (!running.get()) {
                        break;
                    }

                    if (limit != -1 && totalProcessed >= limit) {
                        break;
                    }

                    ListFormResponsesResponse initialResponse = service.forms().responses().list(formId)
                            .setPageToken(pageToken).execute();
                    List<FormResponse> responses = initialResponse.getResponses();

                    if (pageToken != null) {
                        for (FormResponse response : responses) {
                            if (limit != -1 && totalProcessed >= limit) {
                                break;
                            }

                            Map<String, Object> record = parseResponse(response, questionMapping);
                            observer.onNext(record);
                            totalProcessed++;
                        }
                    }
                    pageToken = initialResponse.getNextPageToken();

                } while (pageToken != null);

                logger.info("Successfully fetched {} responses from Google Forms", totalProcessed);
                observer.onComplete();
            } catch (Exception e) {
                logger.error("Error fetching responses: {}", e.getMessage(), e);
                observer.onError(e);
            }
        });

        return () -> {
            logger.error("Requesting stream cancellation");
            running.set(false);
        };
    }

    @Override
    public ConnectorResult read(ConnectorContext context) throws Exception {
        long startTime = System.currentTimeMillis();

        Forms service = createFormsService(context);
        String formId = context.getConfiguration("form_id", String.class).orElse(null);

        Map<String, String> questionMapping = getQuestionMapping(service, formId);
        logger.info("Mapped {} questions in {} ms", questionMapping.size(), System.currentTimeMillis() - startTime);

        ListFormResponsesResponse initialResponse = service.forms().responses().list(formId).execute();
        List<FormResponse> responses = initialResponse.getResponses();

        List<Map<String, Object>> records = new ArrayList<>();
        if (responses != null) {
            for (FormResponse response : responses) {
                records.add(parseResponse(response, questionMapping));
            }
        }

        return ConnectorResult.builder()
                .success(true)
                .message(String.format("Successfully fetched %d responses in %d ms", responses.size(),
                        System.currentTimeMillis() - startTime))
                .recordsProcessed(records.size())
                .records(records)
                .executionTimeMillis(System.currentTimeMillis() - startTime)
                .build();
    }

    private Map<String, String> getQuestionMapping(Forms service, String formId) throws IOException {
        Map<String, String> questionMapping = new HashMap<>();

        Form form = service.forms().get(formId).execute();

        if (form.getItems() != null) {
            for (Item item : form.getItems()) {
                String title = item.getTitle();
                if (title == null || title.isEmpty()) {
                    title = "Untitled Question";
                }

                if (item.getQuestionItem() != null) {
                    String questionId = item.getQuestionItem().getQuestion().getQuestionId();
                    questionMapping.put(questionId, title);
                } else if (item.getQuestionGroupItem() != null) {
                    for (Question question : item.getQuestionGroupItem().getQuestions()) {
                        questionMapping.put(question.getQuestionId(), title);
                    }
                }
            }
        }
        return questionMapping;
    }

    private Map<String, Object> parseResponse(FormResponse response, Map<String, String> questionMapping) {
        Map<String, Object> record = new LinkedHashMap<>();

        record.put("response_id", response.getResponseId());
        record.put("create_time", response.getCreateTime());
        record.put("last_submitted_time", response.getLastSubmittedTime());
        if (response.getRespondentEmail() != null) {
            record.put("respondent_email", response.getRespondentEmail());
        }

        Map<String, Answer> answers = response.getAnswers();
        if (answers != null) {
            for (Map.Entry<String, Answer> entry : answers.entrySet()) {
                String questionId = entry.getKey();
                Answer answer = entry.getValue();

                String questionTitle = questionMapping.getOrDefault(questionId, questionId);
                Object value = extractValue(answer);
                record.put(questionTitle, value);
            }
        }
        return record;
    }

    private Object extractValue(Answer answer) {
        if (answer.getTextAnswers() != null && answer.getTextAnswers().getAnswers() != null) {
            List<String> values = new ArrayList<>();
            for (TextAnswer textAnswer : answer.getTextAnswers().getAnswers()) {
                if (textAnswer.getValue() != null) {
                    values.add(textAnswer.getValue());
                }
            }

            if (values.isEmpty()) {
                return null;
            }

            if (values.size() == 1) {
                return values.get(0);
            }

            return String.join(", ", values);
        }

        if (answer.getFileUploadAnswers() != null && answer.getFileUploadAnswers().getAnswers() != null) {
            return answer.getFileUploadAnswers().getAnswers().stream()
                    .map(FileUploadAnswer::getFileId)
                    .collect(Collectors.joining(", "));
        }

        if (answer.getGrade() != null) {
            return answer.getGrade().getScore();
        }

        return null;
    }

    private Forms createFormsService(ConnectorContext context) throws IOException, GeneralSecurityException {
        String accessToken = context.getConfiguration("access_token", String.class).orElse(null);

        if (accessToken != null) {
            GoogleCredentials credentials;
            String refreshToken = context.getConfiguration("refresh_token", String.class).orElse(null);
            String clientId = context.getConfiguration("client_id", String.class).orElse(null);
            String clientSecret = context.getConfiguration("client_secret", String.class).orElse(null);

            if (refreshToken != null && clientId != null && clientSecret != null) {
                logger.info("Initializing Google Forms Service with OAuth2 Refresh Token");
                credentials = UserCredentials.newBuilder()
                        .setClientId(clientId)
                        .setClientSecret(clientSecret)
                        .setRefreshToken(refreshToken)
                        .setAccessToken(new AccessToken(accessToken, null))
                        .build();
            } else {
                logger.info("Initializing Google Forms Service with Access Token");
                credentials = GoogleCredentials.create(new AccessToken(accessToken, null));
            }

            return new Forms.Builder(
                    GoogleNetHttpTransport.newTrustedTransport(),
                    GsonFactory.getDefaultInstance(),
                    new HttpCredentialsAdapter(credentials))
                    .setApplicationName(APPLICATION_NAME)
                    .build();
        }

        String credentialPath = context.getConfiguration("credential_path", String.class).orElse(null);
        Object credentialJson = context.getConfiguration().get("credential_json");

        InputStream credentialsStream;
        if (credentialJson instanceof String) {
            logger.info("Initializing Google Forms Service with Service Account (JSON Content)");
            credentialsStream = new ByteArrayInputStream(((String) credentialJson).getBytes(StandardCharsets.UTF_8));
        } else if (credentialPath != null) {
            File file = new File(credentialPath);
            if (file.exists()) {
                logger.info("Initializing Google Forms Service with Service Account (File Path): {}", credentialPath);
                credentialsStream = new FileInputStream(file);
            } else {
                URL url = getClass().getClassLoader().getResource(credentialPath);
                if (url != null) {
                    logger.info("Initializing Google Forms Service with Service Account (URL): {}", url);
                    credentialsStream = url.openStream();
                } else {
                    throw new IOException("Service account file not found at: " + credentialPath);
                }
            }
        } else {
            throw new IllegalArgumentException(
                    "Missing authentication credentials. Use either access_token, refresh_token, client_id, client_secret, or credential_path/credential_json.");
        }

        List<String> scopes = Arrays.asList(
                FormsScopes.FORMS_BODY_READONLY,
                FormsScopes.FORMS_RESPONSES_READONLY);

        GoogleCredentials credentials = GoogleCredentials.fromStream(credentialsStream)
                .createScoped(scopes);

        return new Forms.Builder(
                GoogleNetHttpTransport.newTrustedTransport(),
                GsonFactory.getDefaultInstance(),
                new HttpCredentialsAdapter(credentials))
                .setApplicationName(APPLICATION_NAME)
                .build();
    }
}
