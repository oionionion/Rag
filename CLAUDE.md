# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

DocMind, based on PaiSmart, is currently positioned as a personal knowledge base for authorized historical project documents, study notes, and already-read papers with notes. The owner uses it to recall content, locate sources, and prepare handovers; group-project materials do not imply a shared team deployment. See `docs/product-positioning.md` (2026-11-01). UI branding is DocMind — 个人知识库助手 (aligned with the resume on 2026-11-09); the frontend package is `docmind`, and the JAR is `docmind-0.0.1-SNAPSHOT.jar`. Upstream attribution and internal persistence identifiers remain intact. Do not change runtime configuration or infer deployment hardware from this product scope. The implementation retains document management, permission-aware retrieval, answers and source references using Spring Boot, Vue 3 and Elasticsearch.

## Development Environment Setup

### Prerequisites
- Java 17
- Maven 3.8.6+
- Node.js 18.20.0+
- pnpm 8.7.0+
- MySQL 8.0
- Elasticsearch 8.10.0
- MinIO 8.5.12
- Kafka 3.2.1
- Redis 7.0.11
- Docker (optional for services)

### Current local quick start
```bash
# Repository root; existing isolated setup only
bash status-local.sh
bash start-local.sh
```

Open `http://localhost:9527`. These wrappers require `/mnt/e/dev/PaiSmart/docmind.py`; they do not install a fresh environment. See [local setup](本地运行说明.md) and [configuration](docs/CONFIGURATION.md) for manual startup. `docs/docker-compose.yaml` is a legacy infrastructure template, not a complete app deployment.

## Common Development Commands

### Backend (Spring Boot)
```bash
# Run application
mvn spring-boot:run

# Build
mvn clean package

# Test
mvn test

# Run with specific profile
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

### Frontend (Vue 3 + TypeScript)
```bash
# Install dependencies
cd frontend && pnpm install

# Development server
pnpm dev

# Build for production
pnpm build

# Type checking
pnpm typecheck

# Linting
pnpm exec eslint src/views/knowledge-base/index.vue

# Preview build
pnpm preview
```

## Architecture Overview

### Backend Structure
```
src/main/java/com/yizhaoqi/smartpai/
├── SmartPaiApplication.java      # Main application entry
├── client/                       # External API clients (DeepSeek, Embedding)
├── config/                       # Configuration classes (Security, JWT, etc.)
├── consumer/                     # Kafka consumers for async processing
├── controller/                   # REST API endpoints
├── entity/                       # JPA entities
├── exception/                    # Custom exceptions
├── handler/                      # WebSocket handlers
├── model/                        # Domain models
├── repository/                   # Data access layer
├── service/                      # Business logic layer
└── utils/                        # Utility classes
```

### Frontend Structure
```
frontend/src/
├── assets/                       # Static assets (SVG, images)
├── components/                   # Reusable Vue components
├── layouts/                      # Page layouts
├── router/                       # Vue Router configuration
├── service/                      # API integration
├── store/                        # Pinia state management
├── views/                        # Page components
└── utils/                        # Utility functions
```

## Key Components

### Core Services
- **DocumentService**: Handles document upload, parsing, and management
- **ElasticsearchService**: Manages document indexing and search
- **VectorizationService**: Converts text to embeddings using AI models
- **ChatHandler**: Processes AI chat interactions with RAG
- **UserService**: User authentication and management
- **ConversationService**: Chat history and session management

### AI Integration
- **DeepSeek API**: Primary LLM for chat responses
- **Embedding API**: Text-embedding-v4 for document vectorization
- **RAG Pipeline**: Document → Chunk → Embedding → Search → Response

### Multi-tenant Architecture
- **Organization Tags**: Permission filtering by uploader OR public flag OR effective organization tags; not physical tenant isolation
- **Permission System**: Public/private document access control
- **User-Organization Mapping**: Flexible user-to-org relationships

## Configuration Files

### Backend Configuration
- `application.yml`: Main configuration with database, Redis, Kafka, AI services
- `application-dev.yml`: Development-specific settings
- `application-docker.yml`: Docker deployment settings

### Frontend Configuration
- `vite.config.ts`: Vite build configuration
- `tsconfig.json`: TypeScript configuration
- `pnpm-workspace.yaml`: Workspace configuration for monorepo

## Database Schema

The application uses MySQL as the primary database with JPA/Hibernate for ORM. Key entities include:
- `User`: User accounts and authentication
- `FileUpload`: Document metadata and storage info
- `Conversation`: Chat sessions and history
- `OrganizationTag`: Multi-tenant organization structure
- `ChunkInfo`: Document chunks for vector search

## External Dependencies

### Services
- **Elasticsearch 8.10.0**: Document search and vector storage
- **Kafka 3.2.1**: Message queue for async file processing
- **Redis 7.0.11**: Caching and session management
- **MinIO 8.5.12**: File storage service
- **MySQL 8.0**: Primary database

### AI Services
- **DeepSeek API**: LLM for generating responses
- **DashScope Embedding**: Text-embedding-v4 for document vectorization

## Development Workflow

### Adding New Features
1. Backend: Create entity → repository → service → controller
2. Frontend: Create API service → store module → Vue component → router configuration
3. Update database schema if needed (JPA auto-generates DDL)
4. Test with both unit and integration tests

### API Development
- Follow RESTful conventions
- Use proper HTTP status codes
- Implement authentication/authorization via JWT
- Add request validation and error handling

### Frontend Development
- Use Vue 3 Composition API with TypeScript
- Follow established component patterns in `/src/components/`
- Use Pinia for state management
- Implement proper TypeScript types for API responses

## Testing

### Backend Testing
```bash
# Run all tests
mvn test

# Run specific test class
mvn test -Dtest=UserServiceTest

# Run with coverage
mvn clean verify
```

### Frontend Testing
```bash
# Type checking
pnpm typecheck

# Linting
pnpm exec eslint src/views/knowledge-base/index.vue

# Build verification
pnpm build
```

## Deployment

### Docker Deployment
```bash
# Build backend
mvn clean package

# Build frontend
cd frontend && pnpm build

# Start services
cd docs && docker-compose up -d
```

### Environment Variables
Key configuration variables that should be set in production:
- `JWT_SECRET_KEY`: JWT signing secret
- `DEEPSEEK_API_KEY`: DeepSeek API credentials
- `EMBEDDING_API_KEY`: Embedding service API key
- Database credentials and service URLs

## Security Considerations

- JWT-based authentication with Spring Security
- Role-based access control (admin/user)
- Organization-tag visibility filtering; review actual OR conditions before describing isolation
- File upload validation and size limits
- CORS configuration for frontend integration
- Input validation and sanitization

## Performance Considerations

- Elasticsearch for efficient document search
- Redis caching for frequently accessed data
- Kafka for asynchronous file processing
- File chunking for large document processing
- Vector embeddings for semantic search
- Connection pooling for database and external services