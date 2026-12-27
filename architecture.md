# Architecture Documentation

## System Overview

Tomato Platform is a backend system for food delivery operations built on Spring Boot with a modular, domain-driven design. The system handles the complete lifecycle of food delivery from order placement through fulfillment and payment.

## High-Level Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                     API Gateway / Load Balancer              │
└─────────────────────────────────────────────────────────────┘
                            │
                            ▼
┌─────────────────────────────────────────────────────────────┐
│                   Spring Boot Application                    │
│                     (Tomato Platform)                        │
│                                                              │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────┐   │
│  │Ordering  │  │Dispatch  │  │ Fleet    │  │Payments  │   │
│  └──────────┘  └──────────┘  └──────────┘  └──────────┘   │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────┐   │
│  │Tracking  │  │  Eval    │  │ Support  │  │ Common   │   │
│  └──────────┘  └──────────┘  └──────────┘  └──────────┘   │
└─────────────────────────────────────────────────────────────┘
                            │
        ┌───────────────────┼───────────────────┐
        ▼                   ▼                   ▼
┌──────────────┐    ┌──────────────┐    ┌──────────────┐
│  PostgreSQL  │    │    Redis     │    │  External    │
│   Database   │    │    Cache     │    │   Services   │
└──────────────┘    └──────────────┘    └──────────────┘
```

## Domain Modules

### 1. Common
**Purpose**: Shared utilities, DTOs, exceptions, and cross-cutting concerns

**Responsibilities**:
- Exception handling and error responses
- Shared data transfer objects
- Utility classes and helpers
- Common configuration
- Security infrastructure (JWT, authentication)

### 2. Ordering
**Purpose**: Order creation, management, and lifecycle

**Key Responsibilities**:
- Order creation and validation
- Order state management (pending, confirmed, preparing, ready, completed, cancelled)
- Menu and item management
- Order history and queries
- Cart management

**Key Entities**:
- Order
- OrderItem
- Menu
- MenuItem

### 3. Dispatch
**Purpose**: Intelligent order routing and driver assignment

**Key Responsibilities**:
- Order-driver matching algorithms
- Route optimization
- Dispatch queue management
- Driver assignment logic
- Load balancing across fleet

**Integration Points**:
- Ordering (receives new orders)
- Fleet (queries available drivers)
- Tracking (initiates tracking on dispatch)

### 4. Fleet
**Purpose**: Driver and vehicle management

**Key Responsibilities**:
- Driver onboarding and profiles
- Vehicle registration and verification
- Driver availability and status tracking
- Shift management
- Performance metrics

**Key Entities**:
- Driver
- Vehicle
- Shift
- DriverStatus

### 5. Payments
**Purpose**: Payment processing and financial transactions

**Key Responsibilities**:
- Payment method management
- Transaction processing
- Refund handling
- Payment reconciliation
- Integration with payment gateways

**Key Entities**:
- Payment
- Transaction
- PaymentMethod
- Refund

### 6. Tracking
**Purpose**: Real-time order and delivery tracking

**Key Responsibilities**:
- Live location tracking
- ETA calculations
- Status updates
- Customer notifications
- Delivery proof (photos, signatures)

**Technologies**:
- WebSocket for real-time updates
- Redis for location caching
- Geospatial queries

### 7. Eval
**Purpose**: Rating and evaluation system

**Key Responsibilities**:
- Order ratings (food quality, delivery experience)
- Driver ratings and reviews
- Restaurant ratings
- Feedback collection and analysis
- Review moderation

**Key Entities**:
- Rating
- Review
- Feedback

### 8. Support
**Purpose**: Customer service and issue resolution

**Key Responsibilities**:
- Ticket creation and management
- Issue escalation
- Customer communication
- Support agent tools
- Knowledge base integration

**Key Entities**:
- Ticket
- Issue
- SupportAgent

## Data Architecture

### Primary Database: PostgreSQL

**Schema Organization**:
- Each domain module has its own schema/namespace for logical separation
- Flyway migrations manage schema evolution
- Referential integrity enforced at database level

**Key Design Patterns**:
- Event sourcing for order state changes
- Soft deletes for audit trail
- Optimistic locking for concurrent updates
- Indexing strategy for query performance

### Cache Layer: Redis

**Use Cases**:
- Session management
- Driver location caching (geospatial data)
- Order status caching for real-time updates
- Rate limiting
- Temporary data (OTPs, tokens)

**Data Structures**:
- Sorted sets for geospatial queries
- Hash maps for session storage
- Pub/Sub for real-time notifications

## API Architecture

### RESTful Design
- Resource-oriented endpoints
- HTTP verbs (GET, POST, PUT, PATCH, DELETE)
- Proper status codes
- HATEOAS principles where applicable

### API Documentation
- OpenAPI 3.0 specification
- Swagger UI for interactive documentation
- Auto-generated from Spring controllers

### Versioning Strategy
- URL-based versioning: `/api/v1/...`
- Backward compatibility maintained for at least 2 versions

## Security Architecture

### Authentication & Authorization
- JWT-based stateless authentication
- Token structure: Header.Payload.Signature
- Refresh token mechanism for extended sessions
- Role-based access control (RBAC)

**Roles**:
- CUSTOMER
- DRIVER
- RESTAURANT
- SUPPORT_AGENT
- ADMIN

### Security Layers
1. **Transport**: HTTPS/TLS in production
2. **Authentication**: JWT tokens with JJWT library
3. **Authorization**: Spring Security method-level security
4. **Input Validation**: Spring Validation annotations
5. **SQL Injection Prevention**: Parameterized queries (JDBC templates)
6. **XSS Prevention**: Sanitization and encoding
7. **CSRF Protection**: Token-based for state-changing operations

### Secret Management
- Environment variables for sensitive configuration
- No secrets in version control
- GitGuardian scanning for leaked secrets

## Integration Architecture

### Internal Communication
- Synchronous REST APIs between modules (current monolith)
- Designed for future extraction into microservices

### External Integrations
- Payment gateways (Stripe, PayPal, etc.)
- SMS providers for notifications
- Email services
- Mapping/geocoding services
- Push notification services

### Event-Driven Patterns (Future)
- Message queues for asynchronous processing
- Event bus for domain events
- Saga pattern for distributed transactions

## Monitoring & Observability

### Application Metrics
- Spring Actuator endpoints
- Prometheus metrics export
- Custom business metrics (orders/min, delivery times, etc.)

### Logging
- Structured JSON logging with Logstash encoder
- Correlation IDs for request tracing
- Log levels: ERROR, WARN, INFO, DEBUG
- Centralized log aggregation (ELK stack ready)

### Health Checks
- `/actuator/health` - overall health
- `/actuator/health/liveness` - liveness probe
- `/actuator/health/readiness` - readiness probe
- Database connectivity checks
- Redis connectivity checks

### Alerting (Future)
- Prometheus Alertmanager
- PagerDuty/OpsGenie integration
- Alert on critical metrics: error rates, response times, database connections

## Deployment Architecture

### Containerization
- Docker images for consistent deployment
- Multi-stage builds for optimized image size
- Health check endpoints integrated

### Orchestration
- Docker Compose for local development
- Kubernetes-ready for production (future)
- Rolling deployments for zero downtime

### Environment Strategy
- **Development**: Local Docker Compose
- **Staging**: Railway/cloud provider
- **Production**: Scalable cloud infrastructure

### Scaling Strategy
- Horizontal scaling behind load balancer
- Stateless application design
- Database connection pooling
- Redis for distributed caching

## Development Architecture

### Build System
- Gradle with Kotlin DSL
- Multi-module support ready
- Dependency management via Spring Dependency Management plugin

### Testing Strategy
1. **Unit Tests**: JUnit 5, Mockito
2. **Integration Tests**: Testcontainers (PostgreSQL, Redis)
3. **API Tests**: Spring MockMvc
4. **Security Tests**: Spring Security Test

### Code Quality
- Static analysis ready (Checkstyle, SpotBugs)
- Code coverage with JaCoCo
- Code review knowledge graph (see AGENTS.md)

## Migration Path: Monolith to Microservices

**Current State**: Modular monolith with clear bounded contexts

**Future Microservices Candidates**:
1. **Ordering Service** - Core order management
2. **Dispatch Service** - Driver assignment and routing
3. **Fleet Service** - Driver and vehicle management
4. **Payment Service** - Payment processing
5. **Tracking Service** - Real-time tracking
6. **Notification Service** - Cross-cutting notifications

**Migration Strategy**:
- Strangler Fig pattern
- Extract services one at a time
- API Gateway for routing
- Shared event bus for communication
- Distributed tracing with OpenTelemetry

## Performance Considerations

### Database Optimization
- Connection pooling (HikariCP)
- Prepared statement caching
- Proper indexing on frequently queried columns
- Query optimization and explain analysis
- Read replicas for scaling reads

### Caching Strategy
- Application-level caching with Redis
- HTTP caching headers for static resources
- Database query result caching
- Cache invalidation on updates

### API Performance
- Pagination for large result sets
- Lazy loading of relationships
- GraphQL for flexible data fetching (future)
- Rate limiting to prevent abuse

## Disaster Recovery

### Backup Strategy
- Automated PostgreSQL backups
- Point-in-time recovery capability
- Redis persistence (RDB + AOF)
- Backup retention policy

### High Availability
- Database replication (master-replica)
- Redis Sentinel for automatic failover
- Application deployed across multiple zones
- Health checks and automatic restarts

## Security Compliance

### Data Protection
- PII encryption at rest and in transit
- Data retention policies
- GDPR compliance considerations
- PCI DSS for payment data

### Audit Logging
- All state-changing operations logged
- User action audit trail
- Immutable audit logs
- Regular security audits

## Future Enhancements

1. **GraphQL API** - Flexible querying for mobile clients
2. **WebSocket** - Real-time bidirectional communication
3. **Service Mesh** - Advanced traffic management (Istio)
4. **API Gateway** - Kong or Spring Cloud Gateway
5. **Distributed Tracing** - Jaeger or Zipkin
6. **Feature Flags** - LaunchDarkly or custom solution
7. **A/B Testing** - Experimentation framework
8. **Machine Learning** - Delivery time prediction, demand forecasting

## References

- [Spring Boot Documentation](https://spring.io/projects/spring-boot)
- [Twelve-Factor App Methodology](https://12factor.net/)
- [Domain-Driven Design](https://martinfowler.com/tags/domain%20driven%20design.html)
- [Microservices Patterns](https://microservices.io/patterns/)
