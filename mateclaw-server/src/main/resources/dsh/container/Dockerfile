# Pass a reviewed, immutable Node 24.22.3+ (24.x) base image (name@sha256:...).
ARG NODE_IMAGE=node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623
FROM ${NODE_IMAGE}
ARG DSH_VERSION
ARG DSH_LOCK_SHA256
# For added versions, stage catalog/<version>.release.json and its frozen lock in this context.
ARG DSH_RELEASE_METADATA=release-catalog.json
LABEL vip.mateclaw.dsh.version="${DSH_VERSION}" \
      vip.mateclaw.dsh.lock-sha256="${DSH_LOCK_SHA256}"
RUN apt-get update \
    && apt-get install -y --no-install-recommends bubblewrap \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /opt/mateclaw-dsh
COPY locks/${DSH_VERSION}.json package-lock.json
COPY release-catalog.json lifecycle-policy.json
COPY ${DSH_RELEASE_METADATA} release-metadata.json
COPY mateclaw-sdk.patch.yml mateclaw-sdk.patch.yml
COPY mateclaw-sdk-launcher.sh bin/dsh
RUN node -e 'const fs=require("fs"),crypto=require("crypto");if(crypto.createHash("sha256").update(fs.readFileSync("package-lock.json")).digest("hex")!==process.env.DSH_LOCK_SHA256)throw Error("lock digest mismatch");const l=JSON.parse(fs.readFileSync("package-lock.json")),m=JSON.parse(fs.readFileSync("release-metadata.json")),r=(m.releases||[m]).find(r=>r.version===process.env.DSH_VERSION),policy=JSON.parse(fs.readFileSync("lifecycle-policy.json"));if(!r)throw Error("release metadata missing");const sdk=l.packages["node_modules/@deepseek-ai/dsh"];if(sdk.version!==r.version||sdk.integrity!==r.integrity)throw Error("release integrity mismatch");const scripts={};for(const [k,v] of Object.entries(l.packages)){if(!k)continue;if(!v.resolved?.startsWith("https://registry.npmjs.org/")||!/^sha512-[A-Za-z0-9+/]{86}==$/.test(v.integrity))throw Error("untrusted artifact");if(v.hasInstallScript){const name=k.split("node_modules/").pop();if(!policy.allowedInstallScripts.includes(name))throw Error("install script policy required: "+name);scripts[name]=true;}}fs.writeFileSync("package.json",JSON.stringify({name:"mateclaw-dsh-runtime",version:"1.0.0",private:true,dependencies:l.packages[""].dependencies,engines:{node:r.nodeRange},allowScripts:scripts}));if(r.managedPatch)fs.chmodSync("bin/dsh",0o755);else{fs.unlinkSync("bin/dsh");fs.symlinkSync("../node_modules/.bin/dsh","bin/dsh");}' \
    && npm ci --engine-strict --registry=https://registry.npmjs.org --no-audit --no-fund \
    && npm cache clean --force
ENTRYPOINT ["/opt/mateclaw-dsh/bin/dsh"]
