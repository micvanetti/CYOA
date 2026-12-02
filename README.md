# Genre Adventure Game

A standalone Angular and Spring Boot game. Choose one of eight genres and one of four difficulty levels; the backend asks the OpenAI API to create a branching story with health risks tuned to that difficulty. The opening scene appears first while the rest of the sections are generated in the background. Choices become available when the full branch map is ready. Health starts at 10; reaching zero ends the game. Game sessions and generated books are held in memory only. Save Progress downloads a JSON save file; Load Saved Game restores one.

## Set up the OpenAI API key

Create an API key in your OpenAI API account and put it in a `.env` file in the project root (next to `run-app.ps1`):

```powershell
OPENAI_API_KEY=your-api-key
```

The launcher loads the key into the backend process environment. The app uses the `gpt-6-luna` model by default. Keep `.env` private and do not commit or share it.

## Run both parts

From the project directory, run:

```powershell
.\run-app.ps1
```

The script opens separate PowerShell windows for Spring Boot and Angular and opens http://localhost:4201. The backend uses port 8081. You can also start them separately:

```powershell
cd .\backend
mvn spring-boot:run
```

```powershell
cd .\frontend
npm install
npm start
```

The OpenAI API needs internet access and an API account with access to the selected model. If the key is missing or rejected, or the account has reached its request limit, the app displays an error message. Ollama is not required.
