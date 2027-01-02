# Third-party notices

The [MIT license](LICENSE) applies to project-owned VeloCache material. Third-party material retains its own copyright and license terms.

## Apache Maven Wrapper

The checked-in [mvnw](mvnw) and [mvnw.cmd](mvnw.cmd) scripts match the Apache Maven Wrapper 3.3.4 only-script distribution, allowing for line endings. The [wrapper configuration](.mvn/wrapper/maven-wrapper.properties) selects Maven 3.9.16 as a separate download. The wrapper scripts retain their upstream headers and are distributed under [Apache License 2.0](LICENSES/Apache-2.0.txt).

The applicable [upstream NOTICE for Maven Wrapper 3.3.4](https://github.com/apache/maven-wrapper/blob/maven-wrapper-3.3.4/NOTICE) is reproduced below.

```
Apache Maven Wrapper
Copyright 2013-2022 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (http://www.apache.org/).

The original idea and initial implementation of the maven-wrapper module is derived
from the Gradle Wrapper which was written originally by Hans Dockter and Adam Murdoch.
Copyright 2007 the original author or authors.
```

## Release and distribution scope

VeloCache v1.0.0 is planned as a source-only release. The repository builds against third-party dependencies and references upstream container images. Those components and images retain their respective licenses, copyright notices and conditions. Review the exact dependency versions, bundled components and applicable notices before redistributing compiled application artifacts, a frontend bundle or container images. Public image redistribution is deferred.

## Redis

At the RC1 inspection, the upstream Linux/amd64 image referenced by `redis:7-alpine` resolved to Redis 7.4.12. That release offers the Redis Source Available License v2 (RSALv2) or the Server Side Public License v1 (SSPLv1). The tag can move. Referencing an upstream image in Compose differs from redistributing that image. Evaluate the license terms for the actual Redis version, hosting provider and planned deployment before hosting the demonstration. [Redis 7.4.12 license](https://github.com/redis/redis/blob/7.4.12/LICENSE.txt)
