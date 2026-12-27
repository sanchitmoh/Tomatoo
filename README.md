# Tomato Platform

A Spring Boot-based backend platform for food delivery operations, handling ordering, dispatch, fleet management, payments, and customer support.

## Overview

Tomato Platform is a production-ready microservices architecture built with Java 21 and Spring Boot 3.4.3. It provides core functionality for food delivery operations including order management, real-time dispatch, fleet coordination, payment processing, and customer tracking.

## Tech Stack

- **Framework**: Spring Boot 3.4.3
- **Language**: Java 21
- **Database**: PostgreSQL with Flyway migrations
- **Cache**: Redis
- **Security**: Spring Security with JWT (JJWT 0.12.6)
- **API Documentation**: SpringDoc OpenAPI 2.8.5
- **Monitoring**: Spring Actuator + Prometheus + Logstash
- **Testing**: JUnit 5, Testcontainers
- **Build**: Gradle (Kotlin DSL)
- **Containerization**: Docker, Docker Compose

## Project Structure

```
src/main/java/com/tomato/
├── common/          # Shared utilities, exceptions, DTOs
├── dispatch/        # Order dispatch and routing logic
├── eval/            # Evaluation and rating services
├── fleet/           # Fleet and driver management
├── ordering/        # Order creation and lifecycle
├── payments/        # Payment processing and transactions
├── support/         # Customer support operations
└── tracking/        # Real-time order tracking
```

## Getting Started

### Prerequisites

- Java 21 or later
- Docker and Docker Compose
- PostgreSQL (or use Docker)
- Redis (or use Docker)

### Local Development

1. **Clone the repository**
   ```bash
   git clone <repository-url>
   cd <project-directory>
   ```

2. **Configure environment variables**
   ```bash
   cp .env.example .env
   # Edit .env with your local settings
   ```

3. **Start infrastructure services**
   ```bash
   docker-compose up -d postgres redis
   ```

4. **Run the application**
   ```bash
   ./gradlew bootRun
   ```

5. **Access the API**
   - Application: http://localhost:8080
   - API Documentation: http://localhost:8080/swagger-ui.html
   - Actuator/Health: http://localhost:8080/actuator/health
   - Metrics: http://localhost:8080/actuator/prometheus

### Running Tests

```bash
# Run all tests
./gradlew test

# Run with coverage
./gradlew test jacocoTestReport
```

### Building for Production

```bash
# Build JAR
./gradlew build

# Build Docker image
docker build -t tomato-platform:latest .
```

## Configuration

The application supports configuration through:
- Environment variables (`.env` file)
- Application properties (`application.properties` / `application.yml`)
- Spring profiles (dev, staging, production)

See `.env.example` for required environment variables.

## API Documentation

Interactive API documentation is available via Swagger UI at `/swagger-ui.html` when the application is running.

## Security

- JWT-based authentication
- Spring Security for endpoint protection
- Secure credential management (see `ENVIRONMENT_SECURITY_AUDIT.md`)
- Input validation with Spring Validation

## Monitoring & Observability

- **Health Checks**: Spring Actuator endpoints
- **Metrics**: Prometheus-compatible metrics export
- **Logging**: Structured JSON logging with Logstash encoder
- **Tracing**: Ready for distributed tracing integration

## Database Migrations

Database schema is managed with Flyway. Migrations are located in `src/main/resources/db/migration/`.

```bash
# Migrations run automatically on application startup
# To run manually:
./gradlew flywayMigrate
```

## Deployment

See `DEPLOYMENT_GUIDE.md` for detailed deployment instructions and `DEPLOYMENT_STATUS.md` for current deployment state.

## Development Tools

This project includes:
- Code review knowledge graph (see `AGENTS.md`)
- AI-assisted development configuration (`.cursorrules`, `CLAUDE.md`)
- Pre-configured Docker environment
- Automated testing with Testcontainers

## Contributing

1. Create a feature branch
2. Make your changes with tests
3. Ensure all tests pass: `./gradlew test`
4. Submit a pull request

## Documentation

- [Architecture Documentation](architecture.md)
- [Deployment Guide](DEPLOYMENT_GUIDE.md)
- [Security Audit](ENVIRONMENT_SECURITY_AUDIT.md)
- [Agent Guidelines](AGENTS.md)

## License

[Add your license information here]

## Support

[Add contact/support information here]
