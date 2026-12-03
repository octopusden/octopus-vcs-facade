package org.octopusden.octopus.vcsfacade.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import org.springframework.util.unit.DataSize
import java.nio.file.Path

@ConfigurationProperties("vcs-facade.provisioning")
data class ProvisioningProperties(
    @DefaultValue("false")
    val enabled: Boolean = false,
    @DefaultValue("50MB")
    val maxContentSize: DataSize = DataSize.ofMegabytes(50),
    /** Where uploaded zips are stored while they are checked and pushed; `java.io.tmpdir` when not set. */
    val tempDir: Path? = null,
)
