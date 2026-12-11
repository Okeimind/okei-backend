<?xml version="1.0" encoding="UTF-8"?>
<!--
  Gera, a partir do license-policy.xml, uma lista no formato que o
  license-maven-plugin lê por URL (um item por linha).
  Parâmetro list: included, excluded ou merges.
-->
<xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
  <xsl:output method="text" encoding="UTF-8"/>
  <xsl:param name="list"/>

  <xsl:template match="/license-policy">
    <xsl:choose>
      <xsl:when test="$list = 'included'">
        <xsl:for-each select="allowed/license">
          <xsl:value-of select="@id"/>
          <xsl:text>&#10;</xsl:text>
        </xsl:for-each>
      </xsl:when>
      <xsl:when test="$list = 'excluded'">
        <xsl:for-each select="denied/license">
          <xsl:value-of select="@id"/>
          <xsl:text>&#10;</xsl:text>
        </xsl:for-each>
      </xsl:when>
      <xsl:when test="$list = 'merges'">
        <xsl:for-each select="*/license">
          <xsl:value-of select="@id"/>
          <xsl:for-each select="name[. != current()/@id]">
            <xsl:text>|</xsl:text>
            <xsl:value-of select="."/>
          </xsl:for-each>
          <xsl:text>&#10;</xsl:text>
        </xsl:for-each>
      </xsl:when>
      <xsl:otherwise>
        <xsl:message terminate="yes">Parâmetro list inválido: use included, excluded ou merges.</xsl:message>
      </xsl:otherwise>
    </xsl:choose>
  </xsl:template>
</xsl:stylesheet>
