if (http.get('http://127.0.0.1:18765/interrupted').status !== 200)
  throw new Error('Kill did not interrupt a partial response');
