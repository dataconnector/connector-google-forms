# Google Forms Connector

Google Forms Connector is a Universal Data Connector implementation that exposes Google Forms responses as structured records. It implements the `DataSource` and `DataStreamSource` contracts so it can be used for batch extraction or long-lived streaming jobs within the `io.github.dataconnector` ecosystem.

## Features

- Retrieve Google Form metadata and map question IDs to the human-friendly titles
- Fetch historical responses in batches or continuously stream new submissions
- Include respondent metadata like submission timestamps and email (when collected)
- Support both Service Account JSON credentials and OAuth2 user tokens
- Gracefully cancel streaming jobs via `StreamCancellable`
- Emit detailed logs and validation errors for misconfiguration

## Requirements

- Java 17+
- Maven 3.9+
- Google Cloud project with the **Google Forms API** enabled
- Credentials with `forms.body.readonly` and `forms.responses.readonly` scopes

## Installation

Add the connector to your Maven project:

```xml
<dependency>
    <groupId>io.github.dataconnector</groupId>
    <artifactId>connector-google-forms</artifactId>
    <version>0.0.1</version>
</dependency>
```

## Configuration

Provide configuration through `ConnectorContext`:

| Key | Type | Required | Description |
| --- | --- | --- | --- |
| `form_id` | string | yes | ID of the Google Form (from the form URL). |
| `limit` | integer | no | Max number of responses to process (`-1` = unlimited). Applies to streaming and batch. |
| `credential_path` | string | *xor* | Filesystem or classpath path to a Service Account JSON. |
| `credential_json` | string | *xor* | Inline Service Account JSON content. |
| `access_token` | string | *xor* | OAuth2 access token with the required scopes. |
| `refresh_token` | string | optional | OAuth2 refresh token (requires `client_id`/`client_secret`). |
| `client_id` / `client_secret` | string | optional | OAuth2 client credentials used with `refresh_token`. |

Exactly one authentication strategy must be configured:

1. **Service Account**: provide `credential_path` or `credential_json`.
2. **OAuth2 User Token**: provide `access_token` with optional `refresh_token`, `client_id`, and `client_secret`.

## Usage

### Read responses once

```java
ConnectorContext context = ConnectorContext.builder()
    .configuration(Map.of(
        "form_id", "1a2B3cFormId",
        "credential_path", "/path/to/service-account.json"))
    .build();

GoogleFormsConnector connector = new GoogleFormsConnector();
ConnectorResult result = connector.read(context);
List<Map<String, Object>> responses = result.getRecords();
```

### Stream responses

```java
StreamObserver observer = new StreamObserver() {
    public void onNext(Map<String, Object> response) {
        // handle incremental response
    }
    public void onComplete() {
        // stream finished
    }
    public void onError(Throwable error) {
        // handle failure
    }
};

ConnectorContext context = ConnectorContext.builder()
    .configuration(Map.of(
        "form_id", "1a2B3cFormId",
        "limit", 500,
        "credential_json", System.getenv("FORMS_SA_JSON")))
    .build();

GoogleFormsConnector connector = new GoogleFormsConnector();
StreamCancellable cancellable = connector.startStream(context, observer);

// ... later
cancellable.cancel();
```

### Sample record

```json
{
  "response_id": "r-123",
  "create_time": "2025-11-21T10:02:04Z",
  "last_submitted_time": "2025-11-21T10:02:04Z",
  "respondent_email": "alice@example.com",
  "What is your role?": "Data Engineer",
  "Attach design": "1AbCdEfGhIjKlMn",
  "Rate the experience": "5"
}
```

## Development

```bash
mvn clean verify
```

- Update `CHANGELOG.md` for user-facing changes
- Follow [CONTRIBUTING.md](./CONTRIBUTING.md) for commit and PR conventions

## Versioning

This project follows [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html). Releases are tracked in [CHANGELOG.md](./CHANGELOG.md) and tagged as `vMAJOR.MINOR.PATCH`.

## Contributing

Contributions are welcome! Please read [CONTRIBUTING.md](./CONTRIBUTING.md) for onboarding steps, coding standards, and Conventional Commits guidance.

## License

Distributed under the [Apache License 2.0](./LICENSE).
