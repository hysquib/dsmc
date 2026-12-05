FROM eclipse-temurin:21-jre-jammy
ENV DEBIAN_FRONTEND=noninteractive

# Use Aliyun Ubuntu mirror for fast builds on Guangzhou Linux servers
RUN sed -i 's|http://archive.ubuntu.com|https://mirrors.aliyun.com|g; s|http://security.ubuntu.com|https://mirrors.aliyun.com|g' /etc/apt/sources.list \
    && apt-get update \
    && apt-get install -y --no-install-recommends \
       xvfb \
       xauth \
       libgl1-mesa-dri \
       libglx-mesa0 \
       libgl1 \
       libglfw3 \
       libopenal1 \
       libx11-6 \
       libxext6 \
       libxrender1 \
       libxtst6 \
       libxi6 \
       libxrandr2 \
       libxcursor1 \
       libxinerama1 \
       libxxf86vm1 \
       python3 \
       ca-certificates \
       curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /opt/dsmc
COPY mc-client/prebuilt/dsmc-bridge.jar /opt/dsmc/dsmc-bridge.jar
COPY mc-client/sync_mods.py /opt/dsmc/sync_mods.py
COPY mc-client/auto_align_mods.py /opt/dsmc/auto_align_mods.py
COPY mc-client/launch_mc.py /opt/dsmc/launch_mc.py
COPY mc-client/entrypoint.sh /opt/dsmc/entrypoint.sh
RUN chmod +x /opt/dsmc/entrypoint.sh /opt/dsmc/sync_mods.py /opt/dsmc/auto_align_mods.py /opt/dsmc/launch_mc.py

EXPOSE 25580
VOLUME ["/data/mc"]
ENTRYPOINT ["/opt/dsmc/entrypoint.sh"]
