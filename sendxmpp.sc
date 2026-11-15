#!/usr/bin/env -S scala-cli shebang
// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright © 2020-2026 Florian Schmaus
//> using scala 3.8.4
//> using option -deprecation
////> using packaging.graalvmArgs "--enable-url-protocols=http,https" -H:IncludeResources=.*
//> using dep org.igniterealtime.smack:smack-java11-full:4.5.0
//> using dep dev.dirs:directories:26
//> using dep org.rogach::scallop:6.0.1
//> using dep com.lihaoyi::os-lib:0.11.8
// scallop and os-lib are compiled with Scala < 3.8, whose lazy vals use sun.misc.Unsafe, which causes a
// warning on JDK 24+. Unlike --sun-misc-unsafe-memory-access=allow, the system property is ignored by older JDKs.
//> using javaOpt -Dsun.misc.unsafe.memory.access=allow
import scala.io.Codec
import scala.io.Source

import java.nio.file.attribute.PosixFilePermission.*

import dev.dirs.ProjectDirectories
import org.jivesoftware.smack.*
import org.jivesoftware.smack.c2s.ModularXmppClientToServerConnection
import org.jivesoftware.smack.c2s.ModularXmppClientToServerConnectionConfiguration
import org.jxmpp.jid.*
import org.jxmpp.jid.impl.JidCreate
import org.minidns.MiniDnsConfiguration
import org.rogach.scallop.*
import os.*

lazy val sendxmppVersion =
  // The jar embeds the version file as resource, see the Makefile.
  val embeddedVersion =
    try Some(os.read(os.resource / "eu.geekplace.sendxmpp" / "version").trim)
    catch case _: os.ResourceNotFoundException => None
  val scriptDir = os.Path(scriptPath, os.pwd) / os.up
  val versionFiles =
    Option.when(os.isDir(scriptDir / ".git"))(scriptDir / "version").toList
      :+ os.root / "var" / "lib" / "sendxmpp-scala" / "version"
  embeddedVersion
    .orElse(versionFiles.find(os.isFile(_)).map(os.read(_).trim))
    .getOrElse("unknown")

// TODO: Move under Conf?
sealed trait MessageSource
case class IsString(message: String) extends MessageSource
case object FromStdin extends MessageSource

def toPath(path: String): Path = os.Path.expandUser(path, os.pwd)

class Conf(args: Seq[String]) extends ScallopConf(args):
  appendDefaultToDescription = true
  version(
    s"sendxmpp ${sendxmppVersion} (Scala 3, Smack ${Smack.getVersion()}, MiniDNS ${MiniDnsConfiguration.getVersion()})"
  )

  val jidConverter = singleArgConverter[Jid](JidCreate.from(_))
  val messageSourceConverter = singleArgConverter[MessageSource](_ match
    case "-" => FromStdin
    case s   => IsString(s)
  )
  val credfileConverter = singleArgConverter[os.Path](toPath(_))

  object Send extends Subcommand("send", "to"):
    descr("Send an XMPP message to the provided recipient.")
    val defaultCredfile =
      val projectDirectories = ProjectDirectories.from(
        "eu.geekplace",
        "Geekplace",
        "sendxmpp",
      )
      val configDir = os.Path(projectDirectories.configDir)
      configDir / "credentials"
    val credfile = opt[os.Path](
      descr =
        "The file with the XMPP credentials. First line must contain the JID, the second line the password.",
      default = Some(defaultCredfile),
    )(using credfileConverter)
    val recipient =
      trailArg[Jid](required = true, descr = "The XMPP address (JID) of the recipient")(using jidConverter)
    val message = trailArg[MessageSource](
      required = true,
      descr = "The message to send. Use '-' to read message from standard input (stdin)",
    )(using messageSourceConverter)
  addSubcommand(Send)

  object License extends Subcommand("license"):
    descr("Show license information")
  addSubcommand(License)

  verify()

val conf = new Conf(args.toIndexedSeq)

conf.subcommand match
  case Some(s: conf.Send.type) => send(s)
  case Some(conf.License)      => license()
  case _ =>
    System.err.println("ERROR: No sub-command specified, must specify one!")
    System.err.println(conf.getHelpString())
    System.exit(1)

def send(args: conf.Send.type) =
  val recipientJid = args.recipient()
  val credfilePath = args.credfile()

  if !os.isFile(credfilePath) then
    System.err.println(s"ERROR: No credentials file found at ${credfilePath}")
    System.exit(1)

  // os.perms() throws on file systems without POSIX permissions, e.g., NTFS on Windows.
  val credfileSupportsPosixPerms =
    credfilePath.toNIO.getFileSystem.supportedFileAttributeViews.contains("posix")
  if credfileSupportsPosixPerms then
    val credfilePerms = os.perms(credfilePath)
    // Group read is fine, e.g., root:sendxmpp with 0640 so that members of the group can send.
    val excessivePerms =
      Seq(GROUP_WRITE, GROUP_EXECUTE, OTHERS_READ, OTHERS_WRITE, OTHERS_EXECUTE)
    if excessivePerms.exists(credfilePerms.contains) then
      System.err.println(
        s"WARNING: Credentials file ${credfilePath} is accessible by others (${credfilePerms}), consider 'chmod 640 ${credfilePath}'"
      )

  val credfileLines = os.read.lines(credfilePath)
  if credfileLines.size < 2 then
    System.err.println(
      s"ERROR: Credentials file ${credfilePath} must contain the JID on the first line and the password on the second line"
    )
    System.exit(1)

  val myJid = JidCreate.entityBareFrom(credfileLines(0))
  val password = credfileLines(1)

  val messageBody = args.message() match
    case IsString(s) => s
    case FromStdin   => Source.fromInputStream(System.in)(using Codec.UTF8).mkString.stripSuffix("\n")

  // The builder adds all known connection modules, i.e., the TCP and the WebSocket transport.
  val connectionConfiguration = ModularXmppClientToServerConnectionConfiguration.builder
    .setXmppAddressAndPassword(myJid, password)
    .build
  val connection = new ModularXmppClientToServerConnection(connectionConfiguration)

  val messageStanza = connection.getStanzaFactory.buildMessageStanza
    .to(recipientJid)
    .setBody(messageBody)
    .build

  try
    connection.connect.login

    connection.sendStanza(messageStanza)
  finally connection.disconnect

def license() =
  val license = new StringBuilder(
    s"""sendxmpp ${sendxmppVersion} - A command line tool to send XMPP messages
Copyright © 2020-2026 Florian Schmaus

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.


Used third party libraries:

"""
  )

  val smackNoticeStream = Smack.getNoticeStream()
  for line <- Source.fromInputStream(smackNoticeStream).getLines() do license.append(line).append('\n')

  print(license)
