for %%g IN (.) do set name=%%~NXg
docker exec -i -t %name%-build-box bash
