for %%g IN (.) do set name=%%~NXg
docker desktop start
docker run --name %name%-build-box -t -d -v .:/project mingc/android-build-box
docker start %name%-build-box
