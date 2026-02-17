## Day 5: Model Versions Benchmark

Goal: run the same prompt with 3 model tiers and compare:
- weak model
- medium model
- strong model

Metrics:
- response time (`latency_ms`)
- tokens (`input_tokens`, `output_tokens`, `total_tokens`)
- cost (if rates are set)

### Run

1. Export API key:
   ```bash
   export OPENAI_API_KEY="your_api_key"
   ```

2. (Optional) set models:
   ```bash
   export OPENAI_MODEL_WEAK="gpt-4.1-nano"
   export OPENAI_MODEL_MEDIUM="gpt-4.1-mini"
   export OPENAI_MODEL_STRONG="gpt-4.1"
   ```

3. (Optional) set pricing per 1M tokens to calculate cost:
   ```bash
   export OPENAI_COST_WEAK_INPUT_PER_1M="0"
   export OPENAI_COST_WEAK_OUTPUT_PER_1M="0"

   export OPENAI_COST_MEDIUM_INPUT_PER_1M="0"
   export OPENAI_COST_MEDIUM_OUTPUT_PER_1M="0"

   export OPENAI_COST_STRONG_INPUT_PER_1M="0"
   export OPENAI_COST_STRONG_OUTPUT_PER_1M="0"
   ```

4. Start app:
   ```bash
   ./gradlew :app:run
   ```

5. Enter one prompt and wait for 3 responses.

Type `exit` to stop.

### Output

The app prints:
- full answers from all 3 models
- metrics table (`latency_ms`, tokens, cost)
- short comparison conclusion
- links to model pages and API docs

Also generates Markdown report in:
- `reports/day5-YYYYMMDD-HHMMSS.md`

### Video checklist (for assignment)

1. Show prompt input once.
2. Show 3 model answers.
3. Show metrics table.
4. Show short conclusion and links.
5. Open generated `reports/*.md` file.
