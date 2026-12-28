# Image user modules run in: Python with pandas, numpy and scikit-learn (MOD-06).
# Built by docker-compose.dev.yml; other installations set DATATURNTABLE_DOCKER_MODULE_BASE_IMAGE.
ARG PYTHON_IMAGE=python:3.14.7-slim-trixie
FROM ${PYTHON_IMAGE}

RUN pip install --no-cache-dir --only-binary=:all: \
        numpy==2.5.5 \
        pandas==3.1.2 \
        scikit-learn==1.10.0 \
        scipy==1.18.1 \
    && python -m compileall -q /usr/local/lib/python3.14/site-packages

# A module gets one CPU and a limited number of processes; without this the numeric libraries
# start one thread per core of the host.
ENV OMP_NUM_THREADS=1 OPENBLAS_NUM_THREADS=1 MKL_NUM_THREADS=1

USER 1000:1000
CMD ["python3"]
