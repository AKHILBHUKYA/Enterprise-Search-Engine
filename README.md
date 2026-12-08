# Enterprise Inventory Search & Reservation Engine

**A Full-Stack Inventory Management Platform Powered by a Custom Transactional Storage Engine**

Built by **Akhil Bhukya**

[LinkedIn](https://www.linkedin.com/in/akhil-bhukya-a42422353/) · [GitHub](https://github.com/AKHILBHUKYA) · [Email](mailto:akhilbhukya132@gmail.com)  [Demo ] (https://enterprisesearch-engine.onrender.com/)

---

## Overview

Enterprise Inventory Search & Reservation Engine is a full-stack application designed to manage inventory, search operations, and temporary reservations.

The project combines a user-friendly web interface, a Java backend, and a custom-built storage engine instead of relying entirely on a traditional database such as PostgreSQL.

The main engineering objective is to understand and implement how database systems manage persistent data, transactions, storage pages, write-ahead logging, and reliable inventory operations.

It demonstrates both application-level development and low-level backend engineering.

## Key Features

- **Inventory Management:** Manage inventory records through the application.
- **Inventory Search:** Search and retrieve inventory information.
- **Reservation Management:** Support temporary inventory reservations.
- **Backend API:** Java-based backend for application operations.
- **Custom Storage Engine:** Page-based disk storage implementation.
- **Write-Ahead Logging:** Maintain a transaction log for recovery-oriented storage operations.
- **Full-Stack Integration:** Connect the web interface with backend APIs.
- **Web Interface:** Browser-based application with interactive functionality.

## Application Architecture

The application is organized into three major layers.

```mermaid
flowchart TB
    U["User"]
    F["Frontend<br/>HTML, CSS, JavaScript"]
    A["Backend API<br/>Java / Spring Boot"]
    E["Inventory & Reservation Engine"]
    S["Custom Storage Engine"]
    D[("Disk Storage")]
    W["Write-Ahead Log"]

    U --> F
    F <-->|HTTP / REST| A
    A --> E
    E --> S
    S --> D
    S --> W
```

### Architecture Components

| Component | Responsibility |
|---|---|
| Frontend | User interaction and inventory interface |
| Backend API | Handles application requests |
| Inventory Engine | Inventory and reservation operations |
| Storage Layer | Manages persistent storage pages |
| Disk Manager | Reads and writes pages |
| Write-Ahead Log | Records operations for recovery-oriented processing |

## Storage Engine Design

Unlike applications that simply delegate all persistence to PostgreSQL, this project explores the internal mechanisms of a storage engine.

The implementation is organized into independent layers.

```mermaid
flowchart TD
    A["Inventory Application"]
    B["Transaction / Engine Layer"]
    C["Index Layer"]
    D["Buffer Pool"]
    E["Storage Manager"]
    F["Disk Manager"]
    G[("Data Files")]
    H["Write-Ahead Log"]

    A --> B
    B --> C
    C --> D
    D --> E
    E --> F
    F --> G
    E --> H
```

*The diagram represents the intended layered architecture. Components are implemented incrementally and should only be marked complete after testing.*

### Storage Engineering Roadmap

| Layer | Component | Status |
|---|---|---|
| 1 | Page and Disk Manager | Implemented |
| 2 | Buffer Pool with LRU eviction | Planned |
| 3 | B+Tree Index | Planned |
| 4 | WAL and Crash Recovery | In progress |
| 5 | Concurrency Control | Planned |
| 6 | Inventory and Reservation API | Application integration |

## Transaction and Reservation Flow

The intended reservation workflow is:

```mermaid
sequenceDiagram
    actor User
    participant UI as Frontend
    participant API as Backend API
    participant Engine as Inventory Engine
    participant Store as Storage Layer

    User->>UI: Search inventory
    UI->>API: Send inventory request
    API->>Engine: Process request
    Engine->>Store: Read inventory data
    Store-->>Engine: Return stored data
    Engine-->>API: Return results
    API-->>UI: Send response
    UI-->>User: Display inventory

    User->>UI: Request reservation
    UI->>API: Submit reservation
    API->>Engine: Process reservation
    Engine->>Store: Persist operation
    Store-->>Engine: Operation result
    Engine-->>API: Reservation response
    API-->>UI: Display result
```

## Technology Stack

**Backend**
- Java
- Spring Boot
- Maven
- REST APIs

**Frontend**
- HTML5
- CSS3
- JavaScript

**Storage Engineering**
- Custom page-based storage
- Disk management
- Write-Ahead Logging
- Transaction-oriented design

**Development Tools**
- Git and GitHub
- IntelliJ IDEA / VS Code
- Postman
- Maven

## Project Structure

```text
inventory-engine/
│
├── src/
│   ├── main/
│   │   ├── java/
│   │   │   └── com/paarth/engine/
│   │   │       ├── storage/
│   │   │       │   ├── Page.java
│   │   │       │   └── DiskManager.java
│   │   │       │
│   │   │       ├── wal/
│   │   │       │   └── WriteAheadLog.java
│   │   │       │
│   │   │       ├── api/
│   │   │       │   └── InventoryController.java
│   │   │       │
│   │   │       ├── EnterpriseBackend.java
│   │   │       └── InventoryApplication.java
│   │   │
│   │   └── resources/
│   │       └── static/
│   │           ├── index.html
│   │           └── auth.js
│   │
│   └── test/
│
├── pom.xml
└── README.md
```

## Getting Started

### Prerequisites

- JDK 17 or later
- Apache Maven
- Git

### 1. Clone the repository

```bash
git clone https://github.com/AKHILBHUKYA/Enterprise-Search-Engine.git
```

### 2. Navigate to the project

```bash
cd Enterprise-Search-Engine
```

### 3. Build the application

```bash
mvn clean install
```

### 4. Run tests

```bash
mvn test
```

### 5. Start the application

```bash
mvn spring-boot:run
```

Open your browser:

```text
http://localhost:8080
```

## Project Screenshots

Screenshots of the actual running application will be added here.

| Application Interface | Inventory Search |
|---|---|
| `docs/images/dashboard.png` | `docs/images/inventory-search.png` |

| Reservation Interface | Application Workflow |
|---|---|
| `docs/images/reservations.png` | `docs/images/application-workflow.png` |

## Engineering Highlights

This project focuses on understanding backend infrastructure beyond ordinary CRUD development.

Key engineering concepts explored:

- Persistent page-based storage.
- Disk I/O and storage management.
- Write-ahead logging.
- Transaction processing.
- Inventory reservation workflows.
- Backend API integration.
- Layered software architecture.
- Testing individual storage components.

## Future Enhancements

- LRU-based buffer pool management.
- B+Tree indexing for efficient data retrieval.
- ARIES-style transaction recovery.
- Two-phase locking and MVCC.
- Improved concurrency control.
- Performance benchmarking under concurrent workloads.

## Author

**Akhil Bhukya**

Computer Science Engineering | Java Full-Stack Developer

- LinkedIn: https://www.linkedin.com/in/akhil-bhukya-a42422353/
- GitHub: https://github.com/AKHILBHUKYA
- Email: akhilbhukya132@gmail.com
- Portfolio: https://portfolio-website-cyan-tau-46.vercel.app/

---

*Designed and developed by Akhil Bhukya — combining full-stack application development with database and storage-engine engineering.*
